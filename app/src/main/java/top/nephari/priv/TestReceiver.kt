package top.nephari.priv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import top.nephari.exec.Executors
import top.nephari.exec.ProotExecutor
import top.nephari.ui.glassSpec
import top.nephari.priv.su.LineShell
import top.nephari.priv.su.SandboxShell
import top.nephari.priv.su.SuShell
import java.io.File

/**
 * 测试入口 —— 「点火 + 自检」一键跑（作者 2026-09-23：「测试端口得留」）
 *
 * 用法（adb，无需解锁屏幕）：
 *   # ① root 档：点火助手 + 自检
 *   adb shell am broadcast -a top.nephari.TEST_IGNITE
 *   adb shell am broadcast -a top.nephari.TEST_IGNITE --es cmd "id; python3 -V"
 *   # ② 裸装档：**在 App 真身里**跑一次 proot（不碰 UI、不依赖 adb input）
 *   adb shell am broadcast -a top.nephari.TEST_PROOT
 *   adb shell am broadcast -a top.nephari.TEST_PROOT --es cmd "dpkg -l | wc -l"
 *
 * 结果落在 <filesDir>/last-test.json（裸装档是 last-proot.json），另外打 log（tag=NephosTest/NephosProot）。
 *
 * ★ 安全（为什么敢 exported）：
 *   除了 exported，还挂 `android.permission.DUMP` —— 这个权限只有 shell / root /
 *   system 持有，**普通 App 拿不到**。所以「别的 App 发个广播就能一键拿 root」这条路是堵死的；
 *   而 adb shell（uid 2000）和 root 照常能触发，正是我们要的自测通道。
 *
 * ★ 为什么裸装档要有这个入口（2026-09-24）：
 *   `run-as` / `su <appuid>` 只保真 **uid**，域还是 ksu/shell ⇒ **uid 保真 ≠ 域保真**；
 *   而 `adb input text` 对中文会 NPE、keyevent 不稳 ⇒ **UI 自动化不可靠**。
 *   经广播进 App 进程自己是**唯一可信的 App 域**，且全程可脚本化。
 */
class TestReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        val app = ctx.applicationContext
        when (intent.action) {
            // ★★ 2026-10-17：把某条连接（按 baseUrl 子串找）的 key 写进保险柜 —— 只给调试/配置用
            "top.nephari.TEST_SETCONNKEY" -> runSetConnKey(app, intent)
            // ★★ 2026-10-17：把向量补全（ensureVectors 每次上限 100 ⇒ 这里循环到没有剩余）
            "top.nephari.TEST_VECFILL" -> runVecFill(app)
            // ★★ 2026-10-17：记忆检索对照（纯文本 vs 混合）—— 每行 {"q","expect"}
            "top.nephari.TEST_MEMBENCH" -> runMemBench(app, intent)
            // ★★ 2026-10-17：批量灌记忆（每行一条 {"title","content","main"}）—— 给检索重测准备语料
            "top.nephari.TEST_IMPORTMEM" -> runImportMem(app, intent)
            // ★★ 2026-10-17：唤醒词编码自测（关键词 → KWS token 串）
            "top.nephari.TEST_ENCODE" -> runEncode(app, intent)
            ACTION_IGNITE -> runIgnite(app, intent)
            ACTION_PROOT -> runProot(app, intent)
            ACTION_MEM -> runMem(app, intent)
            ACTION_TOK -> runTok(app, intent)
            ACTION_TOKFILE -> runTokFile(app, intent)
            ACTION_BENCH -> runBench(app, intent)
            ACTION_PREF -> runPref(app, intent)
            ACTION_NOTIFY -> runNotify(app, intent)
            ACTION_DOC -> runDoc(app, intent)
            ACTION_SU -> runSuDiag(app)
            ACTION_SU_POC -> runSuPoc(app, intent)
            // ★★ 2026-10-17：**沙盒里跑长命令**（pip 装包这种）—— 超时可给，默认 300s
            "top.nephari.TEST_EXEC" -> runSandboxExec(app, intent)
            ACTION_ADB_WIRED -> runAdb(app, intent, false)
            ACTION_ADB_WIRELESS -> runAdb(app, intent, true)
            ACTION_ADB_AUTO -> runAdbAuto(app, intent)
            ACTION_ADB_PUBKEY -> runAdbPubkey(app)
            ACTION_ADB_ENSURE -> runAdbEnsure(app, intent)
            ACTION_ADB_STATUS -> runAdbStatus(app)
            ACTION_ADB_SELFTEST -> {
                val p = top.nephari.priv.adb.ShellAnchorProvider.last
                Log.i(TAG, "ADB 自测重跑 ⇒ provider=${p != null}")
                if (p != null) Thread { p.selfTest() }.start()
            }
            ACTION_TEST_HOST -> runTestHost(app, intent)
            ACTION_TEST_SANDBOX -> runTestSandbox(app, intent)
            ACTION_SBDNS -> runSbdns(app, intent)   // ★★ 乙-21（r212）：沙盒 DNS / 网络就绪自检
            ACTION_TOOL -> runTool(app, intent)
            ACTION_TIERS -> runTiers(app, intent)
            ACTION_TIERLOG -> runTierLog(app)
            ACTION_TIERCFG -> runTierCfg(app, intent)
            // ★★ r174：语音自检（ASR 听转写 / TTS 出声 / 声学回声证明）
            ACTION_VOICE -> runVoice(app, intent)
            // ★★ r175：ui 域 + 无障碍自检（读树/点击/输入/手势/滚动/开关无障碍）
            ACTION_UI -> runUi(app, intent)
            // ★★ r176：adb 无线调试「配对」腿（发现配对口 / 纯算法自检 / 真配对）
            ACTION_PAIR -> runPair(app, intent)
            // ★★ r179：本地工具（local 域）自检（list/call/on/off/reset/status）
            ACTION_LOCAL -> runLocal(app, intent)
            // ★★ r188：JS（local_js）自检（1+2 / 循环 / JSON / console / 死循环 / 大分配 / 中文emoji）
            ACTION_JS -> runJs(app, intent)
            // ★★ r191：helper 自动对齐（探活 + 指纹比对 + 按需热重启）；结果写 files/last-align.json
            ACTION_ALIGN -> runAlign(app, intent)
            // ★★ 乙-1（2026-09-27）：许可模型 ＋ 判口自检；结果写 files/last-perm.json
            ACTION_PERM -> runPerm(app, intent)
            // ★★ r198（乙-7）：多家 TTS 自检（status/set/voices/probe/synth/play/reset）
            ACTION_TTS -> runTts(app, intent)
            // ★★ 乙-10（r201）：语音会话（VoiceMode 通话式界面）驱动/自检
            ACTION_VM -> runVoiceMode(app, intent)
            // ★★ 乙-11（r202）：人格 / 工作区 / 记忆 scope 自检（status/run/new/switch/ws/mem/cleanup）；结果写 files/last-persona.json
            ACTION_PERSONA -> PersonaTest.run(app, intent)
            // ★★ 乙-12（r203）：记忆管理 UI 自检（status/run/cleanup/nav/prompt）；结果写 files/last-memui.json
            ACTION_MEMUI -> MemUiTest.run(app, intent)
            // ★★ beta 0.3.0：公式渲染真机看图（seed / cleanup）——塞一条固定 assistant 消息，与模型无关
            ACTION_MATHUI -> MathUiTest.run(app, intent)
            // ★★ beta 0.3.x：WebDAV 出口自检（test/run/list/cleanup；与界面共用同一个 Webdav 实现）
            ACTION_WEBDAV -> WebdavTest.run(app, intent)
            // ★★ beta 0.5.0：用量页自检（seed / cleanup —— 只动标题带「用量自检」的会话）
            ACTION_USAGE -> UsageSeed.run(app, intent)
            ACTION_MEMHIDE -> MemHideTest.run(app, intent)   // ★★ 乙-20（r211）：记忆「从我这里移除」
            ACTION_MEMDEC -> MemDecTest.run(app, intent)   // ★★ 乙-15（r206）：记忆三决策 / top-k / 定长
            // ★★ 乙-13（r204）：App 备份/还原 ＋ 酒馆卡兼容（status/export/list/preview/restore/card/importcard/rotate/run/cleanup）；结果写 files/last-backup.json
            ACTION_BACKUP -> BackupTest.run(app, intent)
            // ★★ 乙-14（r205）：读通知 / 勿扰 自检（status/names/list/self/dnd/dndset/jump/caps/gate）；结果写 files/last-notif.json
            ACTION_NOTIF -> runNotif(app, intent)
            // ★★ r210（乙-19）：用户档案（全局一份）自检（status/run/set/get/clear/cleanup）；结果写 files/last-profile.json
            ACTION_PROFILE -> ProfileTest.run(app, intent)
            // ★★ 乙-24（r215）：root 档闸④（App 主进程直发 admin.*，留原文）；结果写 files/last-rootadmin.json
            ACTION_ROOTADMIN -> runRootAdmin(app, intent)
            // ★★ 乙-25（r216）：界面小步自检 —— 种一条演示会话（工具药丸/记忆卡/表格卡/许可卡），走聊天页真渲染
            ACTION_UIPOLISH -> runUiPolish(app, intent)
            // ★★ r218（乙-27）：对话返回体验三件套自检 —— 合成引擎事件进聊天页**真渲染**（无模型也能截图）
            ACTION_ANIM -> runAnim(app, intent)
            // ★★ r224（乙-34 · A13）：个性化主题自检（dump/colors/setmode/setpalette/setseed/setbg/setopacity/setscrim/setglobal/image/save/switch/list/reset）
            ACTION_THEME -> runTheme(app, intent)
            // ★★ r229（乙-40 · A4）：导出会话自检（status/seed/md/txt/json/image/batch/big/cleanup）→ files/last-export.json
            ACTION_EXPORT -> runExport(app, intent)
            // ★★ r232（乙-43 · A3）：收藏 / 文件夹自检（status/seed/fav/unfav/list/pin/archive/folder-*/reopen/backup-rt/cleanup）→ files/last-fav.json
            ACTION_FAV -> runFav(app, intent)
            // ★★ r233（乙-44 · A2）：编辑 / 重发 / 分支自检（status/seed/branch/list/switch/edit-text/export/reopen/cleanup）→ files/last-branch.json
            ACTION_BRANCH -> runBranch(app, intent)
            // ★★ r234（乙-45 · A5）：技能库自检（status/seed/new/edit/dup/del/up/down/list/apply/insert/reopen/backup-rt/cleanup）→ files/last-skill.json
            ACTION_SKILL -> runSkill(app, intent)
            // ★★ r236（乙-47）：MCP 服务器自检（status/add/connect/connfail/list/call/export/backup-rt/token/reopen/cleanup）→ files/last-mcp.json
            ACTION_MCP -> runMcp(app, intent)
            ACTION_WORLDINFO -> runWorldInfo(app, intent)
            // ★★ r238（乙-49 · A9）：统一导航（NAV）自检（status/open/setlast/cleanup）→ files/last-nav.json
            ACTION_NAV -> runNav(app, intent)
            // ★★ r240（乙-51 · A12）：思考段 / 附件 UI 展示自检
            ACTION_THINKATTACH -> runThinkAttach(app, intent)
            // ★★ r241（乙-52 · A11）：多套沙盒各自绑不同可写目录（status/seed/list/new/active/add/rm/perms/sandbox/reopen/backup-rt/cleanup）
            ACTION_SBDIRS -> SbDirsTest.run(app, intent)
            // ★★ r293（P2）：位置卡片兑底（manual/map/auto/perm）→ files/last-loccard.json
            ACTION_LOCCARD -> runLocCard(app, intent)
        }
    }

    /**
     * ★★ r175：ui 域 / 无障碍自检钩子（真机验收用）
     *
     *   # 状态（无障碍开没开 + 是否已授权 ui 域）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_UI --es do status
     *   # ui 动作（例：读树 / 点击 / 输入 / 手势 / 滚动）
     *   ... -a top.nephari.TEST_UI --es do dump
     *   ... -a top.nephari.TEST_UI --es do click --es sel "text=设置"
     *   ... -a top.nephari.TEST_UI --es do setText --es sel "id=search" --es value "hello"
     *   ... -a top.nephari.TEST_UI --es do gesture --es sel "swipe 540,1600,540,600 300"
     *   ... -a top.nephari.TEST_UI --es do scroll --es sel "forward"
     *   # adb 自开 / 自关无障碍（走 su→adb 档 · 仍经唯一判口）
     *   ... -a top.nephari.TEST_UI --es do enable   （或 on）
     *   ... -a top.nephari.TEST_UI --es do disable  （或 off）
     *
     * 结果 → <filesDir>/last-ui.json（另外 log tag=NephosTest）
     * ★ 不绕任何闸：全部走 `ToolRegistry`/`TierRouter` 那条（与 UI 同一条）。
     */
    private fun runUi(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            top.nephari.priv.PrivilegeManager.init(app)
            top.nephari.exec.TierRouter.init(app)
            top.nephari.tools.HostShell.init(app)
            top.nephari.tools.LocalTools.init(app)   // ★ 2026-10-17：本地工具（提醒等）要靠它拿 Context
            runCatching { Thread.sleep(500) }          // 等 refresh() 把 su 档落定
            val out = org.json.JSONObject()
            val doWhat = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty()
            out.put("do", doWhat)
            try {
                when (doWhat) {
                    "status" -> {
                        out.put("a11y", top.nephari.a11y.A11yExecutor.statusLine(app))
                        out.put("enabledInSystem", top.nephari.a11y.A11yExecutor.enabledInSystem(app))
                        out.put("live", top.nephari.a11y.NephariA11yService.INSTANCE != null)
                        out.put("why", top.nephari.a11y.A11yExecutor.whyNotLine(app))
                        out.put("uiPerm", top.nephari.exec.Perms.effective(top.nephari.exec.PermSlot.UI_ACTIONS).label +
                            "（" + top.nephari.exec.Perms.sourceOf(top.nephari.exec.PermSlot.UI_ACTIONS) + "）")
                        out.put("uiGranted", top.nephari.exec.Perms.effective(top.nephari.exec.PermSlot.UI_ACTIONS)
                            == top.nephari.exec.PermState.AUTO)
                        out.put("wasOn", top.nephari.Prefs.a11yWasOn)
                        out.put("autoReenable", top.nephari.Prefs.a11yAutoReenable)
                        out.put("tier", top.nephari.exec.TierRouter.currentLine(app))
                    }
                    "enable", "on" -> {
                        val o = top.nephari.a11y.A11yExecutor.enableViaRouter(app)
                        out.put("ok", o.ok)
                        out.put("via", top.nephari.exec.TierRouter.doneBy(o))
                        out.put("detail", o.detail); out.put("trace", o.trace)
                    }
                    "disable", "off" -> {
                        val o = top.nephari.a11y.A11yExecutor.disableViaRouter(app)
                        out.put("ok", o.ok)
                        out.put("via", top.nephari.exec.TierRouter.doneBy(o))
                        out.put("detail", o.detail); out.put("trace", o.trace)
                    }
                    else -> {
                        val action = intent.getStringExtra("action") ?: when (doWhat) {
                            "dump", "read" -> "ui.dump"
                            "click", "tap" -> "ui.click"
                            "settext", "text", "input" -> "ui.setText"
                            "gesture", "swipe", "long" -> "ui.gesture"
                            "scroll" -> "ui.scroll"
                            else -> "ui.dump"
                        }
                        val sel = intent.getStringExtra("sel").orEmpty()
                        val payload = intent.getStringExtra("payload") ?: when (action) {
                            "ui.click" -> top.nephari.tools.ToolRegistry.selectorJson(sel)
                            "ui.setText" -> org.json.JSONObject(top.nephari.tools.ToolRegistry.selectorJson(sel))
                                .put("value", intent.getStringExtra("value") ?: "").toString()
                            "ui.gesture" -> top.nephari.tools.ToolRegistry.gestureJson(sel)
                            "ui.scroll" -> top.nephari.tools.ToolRegistry.scrollJson(sel.ifBlank { "forward" })
                            else -> "{}"
                        }
                        out.put("action", action); out.put("payload", payload)
                        val o = top.nephari.exec.TierRouter.run(app, action, payload)
                        out.put("ok", o.ok)
                        out.put("via", top.nephari.exec.TierRouter.doneBy(o))
                        out.put("tier", o.tier?.id ?: "none")
                        out.put("detail", o.detail); out.put("trace", o.trace)
                    }
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "UI ⇒ $text")
            runCatching { File(app.filesDir, "last-ui.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r176：adb 无线调试「配对」自检钩子
     *
     *   # 纯算法自检（**不需要 6 位码、不需要设备配合**）：Conscrypt 导出能力 + SPAKE2 数值对拍
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PAIR --es do probe
     *   # 发现配对端口（mDNS `_adb-tls-pairing._tcp`）—— 没开配对面板就是「未发现」
     *   ... -a top.nephari.TEST_PAIR --es do discover
     *   # 已配对状态
     *   ... -a top.nephari.TEST_PAIR --es do status
     *   # 真配对（★ 需作者在手机上念出 6 位码；端口不给就现发现）
     *   ... -a top.nephari.TEST_PAIR --es do pair --es code 123456 [--ei port 37000]
     *
     *   ★ r180（配对反馈自检）：
     *   ... -a top.nephari.TEST_PAIR --es do simok [--ei port 35375] [--es msg "…"]   # 注入「配对成功」
     *   ... -a top.nephari.TEST_PAIR --es do simfail [--es msg "…"]                  # 注入「配对失败」
     *   ... -a top.nephari.TEST_PAIR --es do submit --es code 123456 [--es from remote] # 真·提交填码路径
     *   ... -a top.nephari.TEST_PAIR --es do pairstate            # 卡片事实源（PairState）现状
     *   ... -a top.nephari.TEST_PAIR --es do prefsdump [--es code 123456] # 存储口径 + 6 位码有没落盘
     *
     * 结果 → <filesDir>/last-pair.json（另外 log tag=NephosTest）
     */
    private fun runPair(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            val out = org.json.JSONObject()
            val doWhat = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", doWhat)
            try {
                when (doWhat) {
                    "probe", "selftest" -> out.put("probe", top.nephari.net.AdbPairingClient.probe())
                    "discover" -> {
                        val p = top.nephari.net.AdbPairingClient.discoverPairPort(app, 8_000)
                        out.put("port", p ?: org.json.JSONObject.NULL)
                        out.put(
                            "detail",
                            if (p != null) "发现配对口（_adb-tls-pairing._tcp）= $p"
                            else "未发现 `_adb-tls-pairing._tcp`（设备侧配对面板没开 ⇒ 正常；开了才有广播）",
                        )
                    }
                    "pair" -> {
                        val code = intent.getStringExtra("code").orEmpty()
                        var port = intent.getIntExtra("port", 0)
                        if (port <= 0) port = top.nephari.net.AdbPairingClient.discoverPairPort(app, 8_000) ?: 0
                        if (port <= 0) {
                            out.put("ok", false)
                            out.put("stage", "discover")
                            out.put("detail", "未发现 `_adb-tls-pairing._tcp` ⇒ 先在手机：设置 → 开发者选项 → 无线调试 → 「使用配对码配对设备」")
                        } else {
                            val r = top.nephari.net.AdbPairingClient.pair(app, port, code)
                            out.put("ok", r.ok)
                            out.put("stage", r.stage)
                            out.put("detail", r.message)
                            out.put("ms", r.ms)
                            out.put("log", r.log)
                        }
                    }
                    "notify" -> {
                        // ★ r177：挂出「通知栏填码」通知（前台服务）—— 真机验收入口
                        top.nephari.priv.adb.AdbPairingService.startFlow(app)
                        Thread.sleep(400)
                        out.put("showing", top.nephari.priv.adb.AdbPairingService.isShowing())
                        out.put("status", top.nephari.priv.adb.AdbPairingService.statusLine())
                        out.put("detail", "已请求挂出配对通知（标题「" + top.nephari.priv.adb.AdbPairingService.TITLE + "」）")
                    }
                    "notifstatus" -> {
                        out.put("showing", top.nephari.priv.adb.AdbPairingService.isShowing())
                        out.put("busy", top.nephari.priv.adb.AdbPairingService.isBusy())
                        out.put("status", top.nephari.priv.adb.AdbPairingService.statusLine())
                    }
                    "cancelnotif" -> {
                        top.nephari.priv.adb.AdbPairingService.cancel(app)
                        Thread.sleep(300)
                        out.put("showing", top.nephari.priv.adb.AdbPairingService.isShowing())
                    }
                    "setclip" -> {
                        // 往剪贴板塞内容 —— 验收剪贴板兜底通路。
                        // ★ r178：支持多 item（--es items "前半|后半"）；★ r179 起**只读第一个 item**（不再拼接）
                        //   保留这个塞法只为对比「首 item 之外的被忽略」——严格取码只认整段是 6 位数字
                        val cm = app.getSystemService(android.content.ClipboardManager::class.java)
                        val items = intent.getStringExtra("items")
                        if (items != null) {
                            val arr = items.split("|")
                            val clip = android.content.ClipData.newPlainText("paircode", arr[0])
                            for (i in 1 until arr.size) clip.addItem(android.content.ClipData.Item(arr[i]))
                            cm?.setPrimaryClip(clip)
                            out.put("items", arr.size)
                            out.put("detail", "已把 ${arr.size} 个 item 写进剪贴板（写的人是 App 自己）")
                        } else {
                            val c = intent.getStringExtra("code")?.takeIf { it.isNotBlank() } ?: "123456"
                            cm?.setPrimaryClip(android.content.ClipData.newPlainText("paircode", c))
                            out.put("set", c)
                            out.put("detail", "已把「$c」写进剪贴板（写的人是 App 自己）")
                        }
                    }
                    "clipread" -> {
                        // 广播态（多半没焦点）读剪贴板 —— 只为如实观测 Android 10+ 的后台读限制
                        val raw = top.nephari.priv.adb.AdbPairingReceiver.readClipboard(app)
                        out.put("raw", raw ?: org.json.JSONObject.NULL)
                        out.put("code", top.nephari.priv.adb.AdbPairingReceiver.strictCode(raw) ?: org.json.JSONObject.NULL)
                        out.put("detail", if (raw == null) "广播态读到 null（符合 Android 10+ 无焦点限制）" else "广播态读到了：$raw（r179 起：只读第一个 item，严格取码）")
                    }
                    "clipflow" -> {
                        // 走「剪贴板兜底」同一条路：起透明 Activity 拿焦点读剪贴板 ⇒ 触发配对
                        // ★ r178：--ei probe 1 ⇒ 探针模式（只读+抽码落 last-clip.json，不发起配对）
                        val probe = intent.getIntExtra("probe", 0) == 1
                        runCatching {
                            app.startActivity(
                                android.content.Intent(app, top.nephari.priv.adb.ClipboardPairActivity::class.java)
                                    .putExtra(top.nephari.priv.adb.ClipboardPairActivity.EXTRA_PROBE, probe)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                            out.put("launched", true)
                            out.put("probe", probe)
                        }.onFailure { out.put("launched", false); out.put("error", it.toString()) }
                    }
                    "pairstate" -> {
                        // ★ r180：卡片事实源（PairState）现状 —— 验证「外部入口完成后卡片真的刷新」
                        val s = top.nephari.priv.adb.PairState.flow.value
                        out.put("busy", s.busy)
                        out.put("ok", s.ok ?: org.json.JSONObject.NULL)
                        out.put("line", s.line)
                        out.put("at", s.at)
                    }
                    "simok", "simfail" -> {
                        // ★★ r180：注入「配对成功 / 失败」结果（走与真流程完全相同的出口：通知 + 卡片）
                        val ok = doWhat == "simok"
                        val port = intent.getIntExtra("port", 0).takeIf { it > 0 }
                        top.nephari.priv.adb.AdbPairingService.simulateResult(app, ok, port, intent.getStringExtra("msg"))
                        Thread.sleep(900)   // 服务没在跑时会先挂通知（入口①）再注入
                        val s = top.nephari.priv.adb.PairState.flow.value
                        out.put("injected", if (ok) "ok" else "fail")
                        out.put("showing", top.nephari.priv.adb.AdbPairingService.isShowing())
                        out.put("status", top.nephari.priv.adb.AdbPairingService.statusLine())
                        out.put("stateBusy", s.busy)
                        out.put("stateOk", s.ok ?: org.json.JSONObject.NULL)
                        out.put("stateLine", s.line)
                        out.put("prefsLine", top.nephari.Prefs.adbPairLine())
                    }
                    "submit" -> {
                        // ★ r180：走「填码提交」这条真路（与通知输入框/剪贴板同一条 submit）
                        val from = intent.getStringExtra("from") ?: "remote"
                        top.nephari.priv.adb.AdbPairingService.submit(app, intent.getStringExtra("code").orEmpty(), from, null)
                        Thread.sleep(600)
                        out.put("submitted", true)
                        out.put("from", from)
                        out.put("status", top.nephari.priv.adb.AdbPairingService.statusLine())
                    }
                    "prefsdump" -> {
                        // ★ r180：核对**显示口径 vs 存储口径** + 「6 位码有没有落盘」
                        val all = app.getSharedPreferences("agent", android.content.Context.MODE_PRIVATE).all
                        val pairKeys = org.json.JSONObject()
                        all.keys.filter { it.contains("pair", ignoreCase = true) }.sorted()
                            .forEach { k -> pairKeys.put(k, all[k]?.toString() ?: "null") }
                        out.put("pairKeys", pairKeys)
                        out.put("paired", top.nephari.Prefs.adbPaired)
                        out.put("pairedAt", top.nephari.Prefs.adbPairedAt)
                        out.put("pairPort", top.nephari.Prefs.adbPairPort)
                        out.put("line", top.nephari.Prefs.adbPairLine())
                        val code = intent.getStringExtra("code")
                        if (!code.isNullOrBlank()) {
                            // 全量扫：任何一个存进去的值里带着那个 6 位码 ⇒ 就是漏了
                            val hits = all.filter { (_, v) -> v?.toString()?.contains(code) == true }.keys.toList()
                            out.put("codeLeakKeys", org.json.JSONArray(hits))
                        }
                    }
                    else -> {
                        out.put("paired", top.nephari.Prefs.adbPaired)
                        out.put("pairedAt", top.nephari.Prefs.adbPairedAt)
                        out.put("pairPort", top.nephari.Prefs.adbPairPort)
                        out.put("line", top.nephari.Prefs.adbPairLine())
                    }
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "PAIR ⇒ $text")
            runCatching { File(app.filesDir, "last-pair.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r174：语音自检钩子（`cada6721` 无 root、`input` 被 HyperOS 拦 ⇒ 只能靠钩子驱动）
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_VOICE --es do asr
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_VOICE --es do tts --es text "你好"
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_VOICE --es do acoustic
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_VOICE --es do dump
     *
     * 结果 → <filesDir>/last-voice.json（另外 log tag=NephosTest）
     * ★ 不绕任何闸：走的就是 App 里那套 ASR/TTS 实现（与 UI 同一条）。
     */
    private fun runVoice(app: Context, intent: Intent) {
        val what = intent.getStringExtra("do")?.lowercase() ?: "dump"
        val text = intent.getStringExtra("text") ?: "你好，我是 Nephari，这是一条语音测试。"
        val secs = intent.getIntExtra("secs", 8)
        Thread {
            val out = org.json.JSONObject()
            out.put("do", what)
            try {
                when (what) {
                    "asr" -> {
                        val ctl = top.nephari.speech.AsrRouter.create(app)
                        var transcript = ""
                        ctl.start { t -> transcript = t }
                        Thread.sleep((secs.coerceIn(2, 30)) * 1000L)
                        ctl.stop()
                        Thread.sleep(2500)
                        val st = ctl.state.value
                        out.put("transcript", transcript.ifBlank { st.transcript })
                        out.put("status", st.status.name)
                        out.put("error", st.errorMessage)
                        out.put("ampMax", st.amplitudes.maxOrNull() ?: 0f)
                        ctl.dispose()
                    }
                    "tts" -> {
                        val key = "hook:" + text.hashCode()
                        top.nephari.speech.TtsManager.play(app, key, text, autoPlay = true)
                        var s = top.nephari.speech.TtsManager.ui.value
                        val t0 = System.currentTimeMillis()
                        while (System.currentTimeMillis() - t0 < 40_000) {
                            Thread.sleep(200)
                            s = top.nephari.speech.TtsManager.ui.value
                            if (s.key == key && !s.preparing && !s.playing && s.durationMs > 0 && s.error.isBlank()) break
                            if (s.error.isNotBlank()) break
                        }
                        out.put("ok", s.error.isBlank() && s.durationMs > 0)
                        out.put("durationMs", s.durationMs)
                        out.put("positionMs", s.positionMs)
                        out.put("provider", s.provider)
                        out.put("error", s.error)
                        out.put("bars", top.nephari.speech.TtsManager.barsOf(key, text))
                    }
                    "acoustic" -> {
                        val base = recordPeak(app, 1200)
                        val key = "hook:" + text.hashCode()
                        top.nephari.speech.TtsManager.play(app, key, text, autoPlay = true)
                        Thread.sleep(500)
                        val during = recordPeak(app, 3500)
                        out.put("baselinePeak", base)
                        out.put("duringPeak", during)
                        out.put("heard", during > base * 2.0 + 0.02)
                    }
                    "loopback" -> {
                        // 设备自己放一句已知语音（TTS） ⇒ ASR 同时听 ⇒ 看转写能不能对上
                        val am = app.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                        val oldVol = am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)
                        runCatching { am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC), 0) }
                        val ctl = top.nephari.speech.AsrRouter.create(app)
                        var transcript = ""
                        ctl.start { t -> transcript = t }
                        Thread.sleep(900)
                        top.nephari.speech.TtsManager.play(app, "lb:" + text.hashCode(), text, autoPlay = true)
                        Thread.sleep((secs.coerceIn(4, 25)) * 1000L)
                        ctl.stop()
                        Thread.sleep(2500)
                        val st = ctl.state.value
                        val got = transcript.ifBlank { st.transcript }
                        out.put("expected", text)
                        out.put("transcript", got)
                        out.put("status", st.status.name)
                        out.put("error", st.errorMessage)
                        out.put("ampMax", st.amplitudes.maxOrNull() ?: 0f)
                        out.put("heardSomething", got.isNotBlank())
                        ctl.dispose()
                        runCatching { am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, oldVol, 0) }
                    }
                    "demo", "ui" -> {
                        // 等价于「模型调了 text_to_speech」（可选同时请求起 ASR）
                        top.nephari.data.ConversationRepo.init(app)
                        var convId = top.nephari.data.ConversationRepo.list().firstOrNull()?.id
                        if (convId == null) convId = top.nephari.data.ConversationRepo.newConversation("语音验收")
                        top.nephari.data.ConversationRepo.append(convId, top.nephari.engine.ChatMsg("assistant", text))
                        top.nephari.speech.SpeechBus.requestSpeak(text)
                        if (intent.getBooleanExtra("asr", false)) top.nephari.speech.SpeechBus.requestAsr()
                        out.put("convId", convId)
                    }
                    "speak" -> {
                        // 只请求朗读（不动 DB）—— 给“聊天页已开着”的场景用
                        top.nephari.speech.SpeechBus.requestSpeak(text)
                        if (intent.getBooleanExtra("asr", false)) top.nephari.speech.SpeechBus.requestAsr()
                    }
                    "barstats" -> {
                        // ★★ r223（乙-33）：波形统计（真 RMS 只算一次/条 vs 「示意」重算次数）
                        out.put("barStats", top.nephari.speech.TtsManager.barStats())
                    }
                    "seek" -> {
                        // ★★ r223：程序化 seek 取证（与 UI 同一套 scrubBegin/scrubTo/endScrub）
                        val key = "hook:" + text.hashCode()
                        top.nephari.speech.TtsManager.play(app, key, text, autoPlay = false)
                        var ss = top.nephari.speech.TtsManager.ui.value
                        val t0 = System.currentTimeMillis()
                        while (System.currentTimeMillis() - t0 < 40_000) {
                            Thread.sleep(200)
                            ss = top.nephari.speech.TtsManager.ui.value
                            if (ss.key == key && !ss.preparing && ss.durationMs > 0) break
                            if (ss.error.isNotBlank()) break
                        }
                        val dur = top.nephari.speech.TtsManager.durationOf(key)
                        val to = intent.getIntExtra("ms", (dur / 2).toInt()).toLong()
                        top.nephari.speech.TtsManager.scrubBegin()
                        top.nephari.speech.TtsManager.scrubTo(app, key, to)
                        val preview = top.nephari.speech.TtsManager.ui.value.positionMs
                        top.nephari.speech.TtsManager.endScrub(app, key, to)
                        Thread.sleep(400)
                        out.put("duration", dur)
                        out.put("seekTo", to)
                        out.put("previewMs", preview)
                        out.put("positionAfter", top.nephari.speech.TtsManager.ui.value.positionMs)
                        out.put("playingAfter", top.nephari.speech.TtsManager.ui.value.playing)
                        top.nephari.speech.TtsManager.stop()
                    }
                    "voicelist" -> {
                        // ★★ r223：给长列表滚动取证铺 N 条语音条（**只进 UI 内存，不落库**）
                        val n = intent.getIntExtra("n", 40).coerceIn(1, 200)
                        val oldAuto = top.nephari.Prefs.ttsAutoPlay
                        top.nephari.Prefs.ttsAutoPlay = false
                        for (i in 1..n) top.nephari.speech.SpeechBus.requestSpeak("语音验收 $i/$n：用于压测长列表滚动流畅度的占位语音条文本。")
                        Thread.sleep(600)
                        top.nephari.Prefs.ttsAutoPlay = oldAuto
                        out.put("seeded", n)
                        out.put("autoPlayRestored", top.nephari.Prefs.ttsAutoPlay)
                    }
                    else -> {}
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            out.put("line", kotlinx.coroutines.runBlocking { top.nephari.Prefs.voiceLine(app) })
            runCatching { File(app.filesDir, "last-voice.json").writeText(out.toString()) }
            Log.i(TAG, "voice[$what] ⇒ $out")
        }.start()
    }

    /**
     * ★★ 乙-10（r201）：**语音会话（VoiceMode）自检钩子** —— 驱动当前打开的通话式界面。
     *
     *   ⚠️ 先让本页在前台：`am start -n top.nephari/.MainActivity --es go voice --el conv <id>`
     *      （未打开时 `VoiceSessionBus.current` 为空 ⇒ `attached=false`，如实报）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_VOICEMODE --es do {state|start|stop|pause|resume|interrupt|echo|nostub}
     *      `echo` ⇒ ★ 测试专用回复源（两机都没配模型）；`nostub` ⇒ 回到真模型路
     * 结果 → <filesDir>/last-voicemode.json（另外 log tag=NephosTest）
     */
    private fun runVoiceMode(app: Context, intent: Intent) {
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "state" }
        Thread {
            val out = org.json.JSONObject()
            out.put("do", what)
            try {
                val ctl = top.nephari.speech.VoiceSessionBus.current
                out.put("attached", ctl != null)
                val main = android.os.Handler(android.os.Looper.getMainLooper())
                main.post {
                    runCatching {
                        when (what) {
                            "start" -> ctl?.start()
                            "stop" -> ctl?.stop()
                            "pause" -> ctl?.pauseExternal("★（测试）注入外部中断：模拟来电 / 别的 App 抢焦点 ⇒ 已如实暂停")
                            "interrupt" -> ctl?.simulateExternalInterrupt()
                            "barge" -> ctl?.simulateBargeIn(intent.getStringExtra("text") ?: "停一下")
                            "resume" -> ctl?.resume()
                            "echo" -> ctl?.testResponder = { t -> intent.getStringExtra("reply") ?: "收到，你说的是「$t」。" }
                            "nostub" -> ctl?.testResponder = null
                            else -> {}
                        }
                    }
                }
                Thread.sleep(intent.getIntExtra("wait", 1000).coerceIn(0, 60_000).toLong())
                val s = top.nephari.speech.VoiceSessionBus.state.value
                out.put("phase", s.phase.name)
                out.put("transcript", s.transcript)
                out.put("reply", s.reply)
                out.put("round", s.round)
                out.put("bargeInCount", s.bargeInCount)
                out.put("note", s.note)
                out.put("error", s.error)
                out.put("ttsProvider", s.ttsProvider)
                out.put("speaking", s.speaking)
                out.put("durationMs", s.durationMs)
                out.put("positionMs", s.positionMs)
                out.put("ampMax", s.amplitudes.maxOrNull() ?: 0f)
            } catch (e: Throwable) {
                out.put("error2", e.javaClass.simpleName + ": " + e.message)
            }
            runCatching { File(app.filesDir, "last-voicemode.json").writeText(out.toString()) }
            Log.i(TAG, "VOICEMODE[$what] ⇒ $out")
        }.start()
    }

    /** 录 ms 毫秒，返回峰值（0~1）—— 用来证明「真出声」（声学回声） */
    private fun recordPeak(app: Context, ms: Int): Double {
        val sr = 16000
        val minBuf = android.media.AudioRecord.getMinBufferSize(
            sr, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT
        )
        val bufSize = maxOf(minBuf, sr)
        val rec = try {
            android.media.AudioRecord(
                android.media.MediaRecorder.AudioSource.MIC, sr,
                android.media.AudioFormat.CHANNEL_IN_MONO,
                android.media.AudioFormat.ENCODING_PCM_16BIT, bufSize
            )
        } catch (e: Exception) { return -1.0 }
        if (rec.state != android.media.AudioRecord.STATE_INITIALIZED) { rec.release(); return -1.0 }
        var peak = 0.0
        val buf = ByteArray(bufSize)
        try {
            rec.startRecording()
            val end = System.currentTimeMillis() + ms
            while (System.currentTimeMillis() < end) {
                val n = rec.read(buf, 0, buf.size)
                var i = 0
                while (i + 1 < n) {
                    val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toInt()
                    val a = kotlin.math.abs(s) / 32768.0
                    if (a > peak) peak = a
                    i += 2
                }
            }
            rec.stop()
        } catch (e: Exception) {
        } finally { runCatching { rec.release() } }
        return peak
    }

    /**
     * ★★ 乙-14（r205）· C 组：读通知 ＋ 勿扰 自检钩子
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_NOTIF --es do status
     *   ... --es do names                          # 看域总闸下注册了哪些 local_*（含这两个没）
     *   ... --es do list [--es app <包名>]          # 读最近通知 —— ★ 输出**只报条数/应用**，**不落通知正文**
     *   ... --es do self                            # 投一条**本 App 自己的**静音探针通知 → 用**工具面**读回验证 title/text
     *   ... --es do dnd                             # 读当前勿扰模式（未授权 ⇒ 如实拒）
     *   ... --es do dndset --es mode <all|priority|alarms|none>   # 切一次 + 读回确认（验完请复原）
     *   ... --es do jump --es which notif|dnd        # 弹系统授权页（证「跳转可达」）
     *   ... --es do caps                            # 能力清单逐条（✅/⚠️/✗）
     *   ... --es do gate --ez on false               # 域总闸关：证「不注册 + 调用如实拒」
     *
     * 结果 → <filesDir>/last-notif.json
     * ★★ 隐私：本钩子**绝不**把通知的标题/文本写进文件或日志（只写条数/应用名/长度）；
     *    `self` 探针是本 App 自己造的**已知字符串**（不是用户私信），才允许写出来作证。
     */
    private fun runNotif(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            top.nephari.tools.LocalTools.init(app)
            top.nephari.tools.ExecTool.init(app)
            top.nephari.engine.AgentEngine.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            try {
                val caps = Executors.caps(app)
                val notifTool = top.nephari.tools.LocalTool.NOTIFICATIONS.tool
                val dndTool = top.nephari.tools.LocalTool.DND.tool
                when (what) {
                    "names" -> {
                        val arr = top.nephari.tools.ToolRegistry.declarations(caps)
                        val names = (0 until arr.length()).map {
                            arr.getJSONObject(it).getJSONObject("function").getString("name")
                        }
                        out.put("localNames", org.json.JSONArray(names.filter { it.startsWith("local_") }))
                        out.put("notifRegistered", names.contains(notifTool))
                        out.put("dndRegistered", names.contains(dndTool))
                    }
                    "list" -> {
                        val filter = intent.getStringExtra("app")?.trim().orEmpty()
                        out.put("filter", filter)
                        out.put("notifAccess", top.nephari.tools.LocalNotifTools.hasNotifAccess(app))
                        out.put("listenerConnected", top.nephari.notif.NephariNotificationListener.isConnected())
                        if (top.nephari.tools.LocalNotifTools.hasNotifAccess(app)) {
                            // ★ 隐私安全摘要（条数 / 应用 / 长度；**不含**标题与文本）
                            out.put("summary", top.nephari.tools.LocalNotifTools.hookSummary(app, filter.ifBlank { null }, 50))
                        } else {
                            // 未授权 ⇒ 调工具应**如实拒**（不返回空还装成功）
                            out.put("toolResult", top.nephari.tools.LocalTools.run(notifTool, "{\"kind\":\"list\"}"))
                        }
                    }
                    "self" -> {
                        val nm = app.getSystemService(android.app.NotificationManager::class.java)
                        val chId = "nephari_probe"
                        if (android.os.Build.VERSION.SDK_INT >= 26 && nm != null) {
                            val c = android.app.NotificationChannel(chId, "Nephari 探针", android.app.NotificationManager.IMPORTANCE_MIN).apply {
                                setSound(null, null); enableVibration(false); setShowBadge(false)
                            }
                            nm.createNotificationChannel(c)
                        }
                        val title = "NEPHARI-PROBE-5917"
                        val text = "probe-body-Zx9-5917"
                        val n = android.app.Notification.Builder(app, chId)
                            .setSmallIcon(android.R.drawable.ic_dialog_info)
                            .setContentTitle(title).setContentText(text)
                            .build()
                        nm?.notify(9911, n)
                        Thread.sleep(1800)
                        // ★ 用**真·工具面**读回（证明 local_notifications 输出里确实有标题/文本）
                        val s = top.nephari.tools.LocalTools.run(notifTool, "{\"kind\":\"list\",\"limit\":50}")
                        out.put("probeTitle", title); out.put("probeText", text)
                        out.put("toolSawTitle", s.contains(title))
                        out.put("toolSawText", s.contains(text))
                        out.put("toolSawPkg", s.contains(app.packageName))
                        out.put("summary", top.nephari.tools.LocalNotifTools.hookSummary(app, null, 50))
                        runCatching { nm?.cancel(9911) }
                        Thread.sleep(500)
                        out.put("afterCancelCount", top.nephari.tools.LocalNotifTools.hookSummary(app, null, 50).optInt("count"))
                    }
                    "dnd" -> {
                        out.put("dndAccess", top.nephari.tools.LocalNotifTools.hasDndAccess(app))
                        val nm = app.getSystemService(android.app.NotificationManager::class.java)
                        out.put("interruptionFilterRaw", nm?.currentInterruptionFilter)
                        out.put("toolResult", top.nephari.tools.LocalTools.run(dndTool, "{\"kind\":\"get\"}"))
                    }
                    "dndset" -> {
                        val mode = intent.getStringExtra("mode")?.trim().orEmpty().ifBlank { "all" }
                        out.put("mode", mode)
                        out.put("toolResult", top.nephari.tools.LocalTools.run(dndTool, "{\"kind\":\"set\",\"mode\":\"$mode\"}"))
                        val nm = app.getSystemService(android.app.NotificationManager::class.java)
                        out.put("interruptionFilterRaw", nm?.currentInterruptionFilter)
                    }
                    "jump" -> {
                        val which = intent.getStringExtra("which")?.trim()?.lowercase().orEmpty().ifBlank { "notif" }
                        val i = if (which == "dnd") top.nephari.tools.LocalNotifTools.dndAccessIntent()
                        else top.nephari.tools.LocalNotifTools.notifAccessIntent()
                        out.put("which", which); out.put("action", i.action)
                        out.put("opened", top.nephari.tools.LocalNotifTools.open(app, i))
                    }
                    "caps" -> out.put("cap", top.nephari.tools.LocalTools.capabilityLines())
                    "gate" -> {
                        val on = intent.getBooleanExtra("on", false)
                        top.nephari.Prefs.localDomainOn = on
                        val caps2 = Executors.caps(app)
                        val arr = top.nephari.tools.ToolRegistry.declarations(caps2)
                        val names = (0 until arr.length()).map {
                            arr.getJSONObject(it).getJSONObject("function").getString("name")
                        }
                        out.put("domainOn", on)
                        out.put("notifRegistered", names.contains(notifTool))
                        out.put("dndRegistered", names.contains(dndTool))
                        out.put("localCount", names.count { it.startsWith("local_") })
                        if (!on) {
                            // 域总闸关 ⇒ 调用应**如实拒**（拒语不含通知内容）
                            out.put("callNotif", top.nephari.tools.ToolRegistry.runTool(notifTool, "{\"kind\":\"list\"}", caps2))
                            out.put("callDnd", top.nephari.tools.ToolRegistry.runTool(dndTool, "{\"kind\":\"get\"}", caps2))
                        }
                    }
                    else -> {
                        out.put("notifAccess", top.nephari.tools.LocalNotifTools.hasNotifAccess(app))
                        out.put("dndAccess", top.nephari.tools.LocalNotifTools.hasDndAccess(app))
                        out.put("listenerConnected", top.nephari.notif.NephariNotificationListener.isConnected())
                        out.put("domainOn", top.nephari.Prefs.localDomainOn)
                        out.put("cap", top.nephari.tools.LocalTools.capabilityLines())
                        out.put("caps", caps.summary())
                    }
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            // ★★ 隐私（口径）：通知正文 / 勿扰状态 **不进日志** —— 日志只留 op 名；
            //   详细证据只写 <filesDir>/last-notif.json（用户显式要求的验收导出）
            Log.i(TAG, "NOTIF ⇒ do=$what ✓（详情见 files/last-notif.json；★ 日志不含通知正文/勿扰状态）")
            runCatching { File(app.filesDir, "last-notif.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r198（乙-7）：多家 TTS 自检钩子
     *
     *   # 现状
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_TTS --es do status
     *   # 设一家（换家 = 改“设置页家下拉”；key 走保险柜，不落明文）
     *   ... -a top.nephari.TEST_TTS --es do set --es vendor mimo [--es base …] [--es model …] [--es voice 茉莉] [--es key …]
     *   # 拉音色清单（能拉就拉 · 拉不到给内置）
     *   ... -a top.nephari.TEST_TTS --es do voices [--es vendor system|mimo|minimax|…]
     *   # 真合成一段（**不放声**：只验接口 + 归一 + 时长）
     *   ... -a top.nephari.TEST_TTS --es do synth [--es text …]
     *   # 真合成 + **真出声**（走 TtsManager，与聊天页同一条）
     *   ... -a top.nephari.TEST_TTS --es do play [--es text …]
     *   # 清回系统兜底
     *   ... -a top.nephari.TEST_TTS --es do reset
     *
     * 结果 → <filesDir>/last-tts.json
     */
    private fun runTts(app: Context, intent: Intent) {
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
        Thread {
            top.nephari.Prefs.init(app)
            val out = org.json.JSONObject()
            out.put("do", what)
            try {
                when (what) {
                    "set" -> {
                        val id = intent.getStringExtra("vendor") ?: "system"
                        top.nephari.Prefs.ttsVendorId = id
                        val v = top.nephari.speech.TtsCatalog.of(id)
                        if (v != top.nephari.speech.TtsVendor.SYSTEM) {
                            // ★ key 的来路：优先 --es keyfile <路径>（读文件 ⇒ 不进命令行/日志）；否则 --es key
                            val keyExtra = intent.getStringExtra("keyfile")
                                ?.let { p -> runCatching { File(p).readText().trim() }.getOrNull() }
                                ?: intent.getStringExtra("key") ?: ""
                            top.nephari.Prefs.saveTtsCfg(
                                id,
                                intent.getStringExtra("base") ?: top.nephari.Prefs.ttsBase(id),
                                intent.getStringExtra("model") ?: top.nephari.Prefs.ttsModel(id),
                                intent.getStringExtra("voice") ?: top.nephari.Prefs.ttsVoice(id),
                                intent.getFloatExtra("speed", 1f),
                                keyExtra,
                            )
                        }
                        out.put("vendor", id)
                    }
                    "voices" -> {
                        val id = intent.getStringExtra("vendor") ?: top.nephari.Prefs.ttsVendorId
                        val v = top.nephari.speech.TtsCatalog.of(id)
                        val r = kotlinx.coroutines.runBlocking {
                            top.nephari.speech.VoiceCatalog.list(
                                app, v,
                                if (v == top.nephari.speech.TtsVendor.SYSTEM) "" else top.nephari.Prefs.ttsBase(id),
                                if (v == top.nephari.speech.TtsVendor.SYSTEM) "" else top.nephari.Prefs.ttsKey(id),
                            )
                        }
                        out.put("vendor", id); out.put("fetched", r.fetched)
                        out.put("note", r.note); out.put("count", r.list.size)
                        out.put("voices", org.json.JSONArray(r.list))
                    }
                    "probe", "synth" -> {
                        val text = intent.getStringExtra("text") ?: "你好，我是 Nephari，这是一条语音测试。"
                        val p = kotlinx.coroutines.runBlocking { top.nephari.speech.TtsRouter.resolve(app) }
                        out.put("provider", p?.label ?: "（无可用）")
                        if (p != null) {
                            val t0 = System.currentTimeMillis()
                            var bytes = 0; var sr = 0; var ch = 1; var err = ""
                            kotlinx.coroutines.runBlocking {
                                runCatching {
                                    p.generateSpeech(text).collect { c ->
                                        bytes += c.pcm.size; sr = c.sampleRate; ch = c.channels
                                    }
                                }.onFailure { err = it.javaClass.simpleName + ": " + it.message }
                            }
                            out.put("ms", System.currentTimeMillis() - t0)
                            out.put("pcmBytes", bytes); out.put("sampleRate", sr); out.put("channels", ch)
                            out.put("durationMs", top.nephari.speech.Wav.durationMs(bytes, sr, ch))
                            if (err.isNotBlank()) out.put("error", err)
                        }
                    }
                    "play" -> {
                        val text = intent.getStringExtra("text") ?: "你好，我是 Nephari，这是一条语音测试。"
                        val key = "hook:" + text.hashCode()
                        top.nephari.speech.TtsManager.play(app, key, text, autoPlay = true)
                        var s = top.nephari.speech.TtsManager.ui.value
                        val t0 = System.currentTimeMillis()
                        while (System.currentTimeMillis() - t0 < 60_000) {
                            Thread.sleep(200)
                            s = top.nephari.speech.TtsManager.ui.value
                            if (s.key == key && !s.preparing && !s.playing && s.durationMs > 0 && s.error.isBlank()) break
                            if (s.error.isNotBlank()) break
                        }
                        out.put("ok", s.error.isBlank() && s.durationMs > 0)
                        out.put("durationMs", s.durationMs)
                        out.put("positionMs", s.positionMs)
                        out.put("provider", s.provider)
                        out.put("error", s.error)
                        out.put("bars", org.json.JSONArray(top.nephari.speech.TtsManager.barsOf(key, text)))
                    }
                    "reset" -> { top.nephari.Prefs.ttsVendorId = "system"; out.put("vendor", "system") }
                    else -> {}
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            out.put("summary", top.nephari.Prefs.ttsSummary())
            out.put("describe", top.nephari.speech.TtsRouter.describe(app))
            out.put("available", kotlinx.coroutines.runBlocking { top.nephari.speech.TtsRouter.available(app) })
            runCatching { File(app.filesDir, "last-tts.json").writeText(out.toString()) }
            Log.i(TAG, "TTS ⇒ $out")
        }.start()
    }

    /**
     * ★★ adb 档「App 自己点火」（2026-09-26）：App 进程内自己连 adbd → 自己起 shell 助手
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ADB_WIRELESS
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ADB_WIRED --ei port 5555
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ADB_AUTO --ez on true
     *
     * 结果：logcat tag=NephariAdb + <filesDir>/adb-launch.log（含每一步）。
     */
    private fun runAdb(app: Context, intent: Intent, wireless: Boolean) {
        Thread {
            val r = if (wireless) {
                top.nephari.net.AdbLauncher.igniteWireless(app)
            } else {
                top.nephari.net.AdbLauncher.igniteWired(app, intent.getIntExtra("port", 5555))
            }
            Log.i(TAG, "ADB 自点火（${r.how}）ok=${r.ok} stage=${r.stage} ms=${r.ms} ⇒ ${r.detail}")
            runCatching {
                File(app.filesDir, "last-adb-launch.json").writeText(
                    org.json.JSONObject().apply {
                        put("ok", r.ok); put("how", r.how); put("stage", r.stage)
                        put("detail", r.detail); put("ms", r.ms); put("log", r.log)
                    }.toString()
                )
            }
        }.start()
    }

    /**
     * ★ 2026-09-26：导出 App 自持 adb 公钥（→ filesDir/adb.pubkey），并回报指纹/路径/md5。
     *   root 侧助手读走这行公钥写进 /data/misc/adb/adb_keys，无线 connect 口才认得 App 的证书。
     */
    private fun runAdbPubkey(app: Context) {
        val line = try {
            val f = top.nephari.net.AdbKey.writePubkeyForRoot(app)
            val md5 = java.security.MessageDigest.getInstance("MD5").digest(f.readBytes())
                .joinToString("") { "%02x".format(it) }
            "pubkey OK ⇒ ${f.absolutePath}（${f.length()}B, md5=$md5）指纹=" +
                top.nephari.net.AdbKey.fingerprint().take(17)
        } catch (e: Exception) {
            "pubkey 失败：${e.javaClass.simpleName}: ${e.message}"
        }
        Log.i(TAG, line)
        runCatching { File(app.filesDir, "last-adb-pubkey.txt").writeText(line + "\n") }
    }

    /**
     * ★★ 两条链的测试钩子（作者 20:41 item 2）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_HOST --es cmd "id"
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_SANDBOX --es cmd "id"
     *   ⚠️ **不绕任何闸** ✗：宿主那条走 HostShell→TierRouter（四闸/关档/许可照旧）；沙盒那条走 sandbox_exec（跨域闸照旧）
     */
    private fun runTestHost(app: Context, intent: Intent) {
        Thread {
            top.nephari.exec.TierRouter.init(app)
            top.nephari.tools.HostShell.init(app)
            val cmd = intent.getStringExtra("cmd") ?: "id"
            // ★ 走【模型工具】那条链：ToolRegistry(sandbox_exec/host_*) 同源；这里用工具名 host_phone_root_exec
            val out = top.nephari.tools.ToolRegistry.runTool(
                "host_phone_root_exec", org.json.JSONObject().apply { put("cmd", cmd) }.toString(),
                top.nephari.exec.Executors.caps(app))
            val j = org.json.JSONObject().apply {
                put("cmd", cmd); put("tierNow", top.nephari.tools.HostShell.currentLine())
                put("result", out); put("danger", top.nephari.Prefs.dangerLine())
            }.toString()
            Log.i(TAG, "HOST ⇒ $j")
            runCatching { File(app.filesDir, "last-host.json").writeText(j + "\n") }
        }.start()
    }

    /**
     * ★★ 乙-21（r212）：沙盒 DNS / 网络就绪自检 —— 结果写 files/last-sbdns.json
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_SBDNS [--es domain example.com]
     * 判据原文：resolv.conf 内容 ＋ getent ＋ curl -4/-6 各一行。
     */
    private fun runSbdns(app: Context, intent: Intent) {
        Thread {
            val domain = intent.getStringExtra("domain") ?: top.nephari.bootstrap.SandboxNet.CHECK_DOMAIN
            val dns = top.nephari.bootstrap.SandboxNet.currentDns(app)
            val self = top.nephari.bootstrap.SandboxNet.selfCheck(app, domain)
            val cmd = "cat /etc/resolv.conf; echo ---HOSTS---; cat /etc/hosts; echo ---GETENT---; " +
                "getent hosts $domain || getent ahosts $domain || echo NO_RESOLVE; " +
                "echo ---CURL6---; curl -6 -sSI -m 10 https://$domain | head -1; " +
                "echo ---CURL4---; curl -4 -sSI -m 10 https://$domain | head -1"
            val out = top.nephari.tools.ToolRegistry.runTool(
                "sandbox_exec", org.json.JSONObject().apply { put("cmd", cmd) }.toString(),
                top.nephari.exec.Executors.caps(app))
            val j = org.json.JSONObject().apply {
                put("domain", domain)
                put("dns", org.json.JSONArray(dns))
                put("selfCheck", self)
                put("result", out)
            }.toString()
            Log.i(TAG, "SBDNS ⇒ $j")
            runCatching { File(app.filesDir, "last-sbdns.json").writeText(j + "\n") }
        }.start()
    }

    private fun runTestSandbox(app: Context, intent: Intent) {
        Thread {
            val cmd = intent.getStringExtra("cmd") ?: "id"
            val out = top.nephari.tools.ToolRegistry.runTool(
                "sandbox_exec", org.json.JSONObject().apply { put("cmd", cmd) }.toString(),
                top.nephari.exec.Executors.caps(app))
            val j = org.json.JSONObject().apply { put("cmd", cmd); put("result", out) }.toString()
            Log.i(TAG, "SANDBOX ⇒ $j")
            runCatching { File(app.filesDir, "last-sandbox.json").writeText(j + "\n") }
        }.start()
    }

    /**
     * ★★ 两域分家 · 走模型看到的工具派发（验收用）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_TOOL \
     *       --es name sandbox_exec --es arg "pm list packages"
     *   ⇒ 结果落 last-tool.json（看跨域引导 / 沙盒域脚注）
     */
    private fun runTool(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)                       // ★ r170：危险动作开关也在 Prefs
            top.nephari.priv.PrivilegeManager.init(app)       // ★ r170：su 档要助手在线（init 会异步探活）
            top.nephari.exec.TierRouter.init(app)
            top.nephari.tools.HostShell.init(app)
            top.nephari.tools.LocalTools.init(app)   // ★ 2026-10-17：本地工具要靠它拿 Context（否则"上下文未就绪"）
            runCatching { Thread.sleep(600) }                 // 等 refresh() 把 state 落定（READY/NO_HELPER）
            val name = intent.getStringExtra("name") ?: "sandbox_exec"
            val arg = intent.getStringExtra("arg") ?: ""
            val caps = top.nephari.exec.Executors.caps(app)
            // ★ r172：文件三件套吃 path / content（顺带把 arg 也送进去，兼容老那批）
            val argsJson = org.json.JSONObject().apply {
                // ★★ 2026-10-17：`--es arg` 传 JSON 时**按对象展开**（否则只能测吃 cmd 的工具）
                val t = arg.trim()
                if (t.startsWith("{") && t.endsWith("}")) {
                    runCatching {
                        val o = org.json.JSONObject(t)
                        o.keys().forEach { k -> put(k, o.get(k)) }
                    }
                } else {
                    put("cmd", arg)
                }
                intent.getStringExtra("path")?.let { put("path", it) }
                intent.getStringExtra("content")?.let { put("content", it) }
            }.toString()
            val out = top.nephari.tools.ToolRegistry.runTool(name, argsJson, caps)
            val text = org.json.JSONObject().apply {
                put("tool", name); put("arg", arg); put("caps", caps.summary()); put("result", out)
            }.toString()
            Log.i(TAG, "TOOL ⇒ $text")
            runCatching { File(app.filesDir, "last-tool.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ 四档权限 · 跑一次路由（验收用）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_TIERS \
     *       --es action host.screencap --es payload /sdcard/qy.png --es kind auto
     *   kind: auto（按动作名推）/ mgmt / ops
     * 结果：last-tiers.json + logcat tag=NephariTier + files/tier-router.log
     */
    private fun runTiers(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            top.nephari.priv.PrivilegeManager.init(app)     // ★ r170：su 档要助手在线
            top.nephari.exec.TierRouter.init(app)
            runCatching { Thread.sleep(600) }                // 等 refresh() 落定
            val action = intent.getStringExtra("action") ?: "host.screencap"
            val payload = intent.getStringExtra("payload") ?: ""
            val kind = when ((intent.getStringExtra("kind") ?: "auto").lowercase()) {
                "mgmt" -> top.nephari.exec.ActionKind.MGMT
                "ops" -> top.nephari.exec.ActionKind.OPS
                else -> top.nephari.exec.CapsTable.kindOf(action)
            }
            val o = top.nephari.exec.TierRouter.run(app, action, payload, kind)
            val text = org.json.JSONObject().apply {
                put("action", action); put("kind", kind.label); put("payload", payload)
                put("ok", o.ok); put("tier", o.tier?.id ?: "none"); put("detail", o.detail)
                put("trace", o.trace)
            }.toString()
            Log.i(TAG, "TIERS ⇒ $text")
            runCatching { File(app.filesDir, "last-tiers.json").writeText(text + "\n") }
        }.start()
    }

    /** 取路由日志（末尾 N 行，默认 60） */
    private fun runTierLog(app: Context) {
        top.nephari.exec.TierRouter.init(app)
        val n = 60
        val tail = top.nephari.exec.TierRouter.tail(n)
        Log.i(TAG, "TIERLOG ⇒\n$tail")
        runCatching { File(app.filesDir, "last-tier-log.txt").writeText(tail + "\n") }
    }

    /**
     * ★★ 2026-11-27（su-inside-poc）：原来的「闸④ admin.* 真机钩子」（走 PrivilegeClient 专属 socket）
     *   随 helper 一起没了。保留入口、改成 **su 后端自测**（id / info / 指纹），证明通道真的通。
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ROOTADMIN
     *   结果写 files/last-rootadmin.json。
     */
    private fun runRootAdmin(app: Context, intent: Intent) {
        val op = intent.getStringExtra("op") ?: "id"
        Thread {
            top.nephari.Prefs.init(app)
            top.nephari.priv.PrivilegeManager.init(app)
            val myUid = android.os.Process.myUid()
            val myPid = android.os.Process.myPid()
            val r = top.nephari.priv.PrivilegeManager.call(op, "")
            val text = org.json.JSONObject().apply {
                put("op", op)
                put("myUid", myUid); put("myPid", myPid)
                put("suAvailable", top.nephari.priv.PrivilegeManager.available())
                put("state", top.nephari.priv.PrivilegeManager.state.name)
                put("busybox", top.nephari.priv.su.SuBackend.busybox() ?: "none")
                put("rootfs", top.nephari.priv.su.SuBackend.rootfsDir())
                put("tier", top.nephari.priv.su.SuBackend.tierName())
                put("ok", r.isSuccess)
                put("data", r.data ?: "")
                put("error", r.error ?: "")
            }.toString()
            Log.i(TAG, "ROOTADMIN ⇒ $text")
            runCatching { File(app.filesDir, "last-rootadmin.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * 开关某档 / 自动（验收③：关掉某档 ⇒ 验证那档真不被调用）
     *   --es tier su|admin|adb|app --ez on false     （也支持 --es tier clear 清日志）
     *   --es auto false
     */
    private fun runTierCfg(app: Context, intent: Intent) {
        top.nephari.exec.TierRouter.init(app)
        if (intent.hasExtra("auto")) {
            top.nephari.Prefs.tierAuto = intent.getBooleanExtra("auto", true)
        }
        // ★★ 通用口开关（真·整机 root）—— 显式开 / 一键收回
        if (intent.hasExtra("phoneRoot")) {
            top.nephari.Prefs.phoneRootExec = intent.getBooleanExtra("phoneRoot", false)
        }
        // ★★ r170：危险动作各自开关（默认关）——验收「默认关 → 显式开」用
        //   例：--es danger uninstall --ez on true
        intent.getStringExtra("danger")?.let { k ->
            top.nephari.Prefs.setDangerGranted(k, intent.getBooleanExtra("on", true))
        }
        // ★ A 档（全权授权）开关（验收 A 档用）
        if (intent.hasExtra("allowModelMount")) {
            top.nephari.Prefs.allowModelMount = intent.getBooleanExtra("allowModelMount", false)
        }
        // ★★ 文件进出口：模拟【**用户在设置页**】保存清单（不是模型能走的路）
        intent.getStringExtra("mountAdd")?.let { v ->
            val p = v.substringBefore('|'); val ro = v.substringAfter('|', "ro").startsWith("ro")
            top.nephari.Prefs.addMount(p, ro)
        }
        intent.getStringExtra("mountDel")?.let { top.nephari.Prefs.removeMount(it) }
        if (intent.getBooleanExtra("mountClear", false)) {
            top.nephari.Prefs.mountList().forEach { top.nephari.Prefs.removeMount(it.substringBefore('|')) }
        }
        val id = intent.getStringExtra("tier")
        if (id != null) {
            if (id == "clear") {
                top.nephari.exec.TierRouter.clearLog()
            } else {
                val t = top.nephari.exec.PrivTier.entries.firstOrNull { it.id == id }
                if (t != null) top.nephari.Prefs.setTierEnabled(t, intent.getBooleanExtra("on", true))
            }
        }
        val line = "TIERCFG ⇒ " + top.nephari.exec.PrivTier.entries.joinToString(" ") {
            it.short + "=" + top.nephari.Prefs.tierEnabled(it)
        } + " auto=" + top.nephari.Prefs.tierAuto + " | " + top.nephari.exec.TierRouter.phoneRootLine() +
            " | " + top.nephari.Prefs.mountLine()
        Log.i(TAG, line)
        runCatching { File(app.filesDir, "last-tier-cfg.txt").writeText(line + "\n") }
    }

    /** 常驻看护开关（★ 2026-09-26：走前台服务 [AdbHelperService]，先探测再点火） */
    private fun runAdbAuto(app: Context, intent: Intent) {
        val on = intent.getBooleanExtra("on", true)
        top.nephari.priv.adb.AdbHelperWatch.init(app)
        if (on) {
            // ★★ r169 根因修复（2026-09-26 21:3x）：
            //   **从广播里 startForegroundService 会被系统拒**：
            //     `W ActivityManager: startForegroundService() not allowed due to mAllowStartForeground false`
            //   ⇒ 服务没起 ⇒ 看护没跑 ⇒ 点火没发起 ⇒ 授权框不弹（正是症状）
            //   ★ 点火是【自举动作】✗ 不该依赖平台放行 ⇒ **直接在进程内起看护线程**（不靠前台服务）
            //     （前台服务仍试一次，成了就能长期存活；不成也不影响点火 ✓）
            top.nephari.priv.adb.AdbHelperWatch.startWatchdog()
            val fgs = runCatching { top.nephari.priv.adb.AdbHelperService.start(app) }.isSuccess
            Log.i(TAG, "ADB 助手看护 ⇒ 开（直起看护线程 ✓；前台服务=${if (fgs) "已请求" else "被拒/异常 → 不影响点火"}）")
        } else {
            top.nephari.priv.adb.AdbHelperService.stop(app)
            top.nephari.priv.adb.AdbHelperWatch.stopWatchdog()
            Log.i(TAG, "ADB 助手看护 ⇒ 关")
        }
    }

    /**
     * ★★ 本轮主入口：**先探测；在 ⇒ 直接复用（不点火/不弹框）；不在 ⇒ 才点火**。
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ADB_ENSURE
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ADB_ENSURE --ez wired true
     */
    private fun runAdbEnsure(app: Context, intent: Intent) {
        Thread {
            top.nephari.priv.adb.AdbHelperWatch.init(app)
            val wired = intent.getBooleanExtra("wired", false)
            val r = top.nephari.priv.adb.AdbHelperWatch.ensure(preferWireless = !wired)
            val line = "ADB ensure ⇒ ok=${r.ok} reused=${r.reused} how=${r.how} ms=${r.ms} | ${r.detail}"
            Log.i(TAG, line)
            runCatching { File(app.filesDir, "last-adb-ensure.txt").writeText(line + "\n" + r.log) }
        }.start()
    }

    /**
     * ★ 验收状态：助手在不在 / 认领几次 / 点火几次 / 一次真实的能力调用
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ADB_STATUS
     */
    private fun runAdbStatus(app: Context) {
        Thread {
            top.nephari.priv.adb.AdbHelperWatch.init(app)
            val hb = top.nephari.priv.adb.ShellBinderHub
            val alive = top.nephari.priv.adb.AdbHelperWatch.probe(3_000)
            val cap = if (hb.connected) hb.call("cap.id") else "(无 binder)"
            val s = buildString {
                append("ADB STATUS alive="); append(alive)
                append(" connected="); append(hb.connected)
                append(" uid="); append(hb.shellUid); append(" pid="); append(hb.shellPid)
                append(" ctx="); append(hb.shellCtx)
                append(" registers="); append(hb.registers)
                append(" deaths="); append(hb.deathEvents)
                append(" ignites="); append(top.nephari.priv.adb.AdbHelperWatch.ignites)
                append(" watchdog="); append(top.nephari.priv.adb.AdbHelperWatch.watchdogOn)
                append(" | cap.id ⇒ "); append(cap)
            }
            Log.i(TAG, s)
            runCatching { File(app.filesDir, "last-adb-status.txt").writeText(s + "\n") }
        }.start()
    }

    /**
     * ★★ 测试钩子（作者 2026-09-25 11:51 要的）：改/读压缩与窗口那堆 Prefs
     *
     * 为什么要它：三条 token 线全挂在“窗口”上 ✗
     *   ⇒ 不把窗口调小，就得真聊到 128k 才能验（不现实 ✗）
     *   ⇒ 有了它，助手一条广播就能把窗口改成 20k，两轮就看得见提醒/自动压 ✓
     *
     * ★ 安全：只认下面这几个【固定 op】✓ —— 不开任意 key 的写口 ✗
     * 用法（助手直接拄 ✓）：
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PREF
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PREF --es op window --ei v 20000
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PREF --es op window --es ratio 0.9   ← 窗口 = 当前 prompt ÷ 0.9
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PREF --es op auto --ez v false
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PREF --es op turns --ei warn 3 --ei auto 5
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PREF --es op tokens --ei reserve 1500 --ei soft 500 --ei keep 2000
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PREF --es op reset
     */
    /**
     * ★★ r318：「回复完成通知」自检 —— 不用真跑一轮模型也能验通知能不能弹出来。
     *   `am broadcast -a top.nephari.TEST_NOTIFY --ei conv 1 --es title "会话" --es text "答完了"`
     */
    private fun runNotify(app: Context, intent: Intent) {
        val conv = intent.getLongExtra("conv", 1L)
        val title = intent.getStringExtra("title") ?: "Nephari（自检）"
        val text = intent.getStringExtra("text") ?: "这是一条自检通知：答完了"
        top.nephari.notif.ReplyNotify.done(app, conv, title, text)
        android.util.Log.i(TAG, "TEST_NOTIFY 已发：conv=$conv · 前台=${top.nephari.notif.AppVisibility.inForeground}")
    }

    /**
     * ★★ r318：**文档解析自检** —— 给一个文件路径，真跑一遍 `DocText`，把结果打进 logcat。
     *   `am broadcast --receiver-include-background -a top.nephari.TEST_DOC --es path /sdcard/a.docx`
     *   ★ 真机验证用：JVM 单测覆盖不到"设备上的真实文件"（编码/权限/大小都不同）。
     */
    /**
     * ★★ 2026-10-17：`--es base dashscope --es key sk-...` ⇒ 找到该连接并写 key（进保险柜，明文不入库）。
     *   为什么需要：连接 key 存在 Android Keystore 加密的 SecretStore 里，外部（adb/文件）写不进去；
     *   而"百炼 key 配成永久"必须走 App 自己的保存路径。
     */
    /** ★ 循环补向量直到没有剩余（每次上限 100），结果写 files/last-vecfill.txt */
    private fun runVecFill(app: Context) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.memory.MemoryStore.init(app) }
            // 先把 embedder 装起来（补算得有它）
            runCatching { top.nephari.memory.EmbeddingSource.apply(app) }
            var total = 0
            val t0 = System.currentTimeMillis()
            var round = 0
            while (round < 20) {
                val n = runCatching { top.nephari.memory.MemoryStore.ensureVectors(100) }.getOrDefault(0)
                if (n <= 0) break
                total += n; round++
                Log.i(TAG, "VECFILL 第 $round 轮补了 $n 条（累计 $total）")
            }
            val out = "补向量完成：共 $total 条 · $round 轮 · 用时 ${(System.currentTimeMillis()-t0)/1000}s"
            Log.i(TAG, "VECFILL ⇒ $out")
            runCatching { File(app.filesDir, "last-vecfill.txt").writeText(out + "\n") }
        }.start()
    }

    /**
     * 记忆检索对照：`--es file <jsonl>`（每行 `{"q":"问法","expect":"期望命中的内容片段"}`）
     * 在当前档位（纯文本/混合）下跑一遍，报「命中条数/总条数」—— ★ 报条数不报光百分比。
     */
    private fun runMemBench(app: Context, intent: Intent) {
        val path = intent.getStringExtra("file") ?: ""
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.memory.MemoryStore.init(app) }
            val t0 = System.currentTimeMillis()
            var hit = 0; var total = 0
            val miss = ArrayList<String>()
            runCatching {
                File(path).forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    val o = runCatching { org.json.JSONObject(line) }.getOrNull() ?: return@forEachLine
                    val q = o.optString("q"); val expect = o.optString("expect")
                    if (q.isBlank() || expect.isBlank()) return@forEachLine
                    total++
                    // ★ 必须 touchOnHit=false：否则每次命中都会写 hits/recency ⇒ 库越跑越"热"，
                    //   后面的查询看到的是被前面污染过的库 ⇒ 结果依赖顺序、不可复现（bench 的老坑）
                    val hits = runCatching {
                        top.nephari.memory.MemoryStore.search(q, 5, touchOnHit = false)
                    }.getOrDefault(emptyList())
                    if (hits.any { it.content.contains(expect) }) hit++ else miss.add(q)
                }
            }
            val mode = if (top.nephari.Prefs.localVectorOn) "混合(本地向量+关键词)" else "纯文本(关键词)"
            val out = "模式=$mode · 命中 $hit/$total · 用时 ${System.currentTimeMillis()-t0}ms\n" +
                (if (miss.isEmpty()) "" else "未命中：" + miss.joinToString(" | "))
            Log.i(TAG, "MEMBENCH ⇒ $out")
            runCatching { File(app.filesDir, "last-membench.txt").writeText(out + "\n") }
        }.start()
    }

    /** ★ 批量灌记忆：`--es path /data/data/.../files/mems.jsonl`（每行一个 JSON 对象） */
    private fun runImportMem(app: Context, intent: Intent) {
        val path = intent.getStringExtra("path") ?: ""
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.memory.MemoryStore.init(app) }
            var added = 0; var upd = 0; var fail = 0
            val t0 = System.currentTimeMillis()
            runCatching {
                File(path).forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    runCatching {
                        val o = org.json.JSONObject(line)
                        val r = top.nephari.memory.MemoryStore.write(
                            o.optString("content"), source = "import",
                            title = o.optString("title"), main = o.optBoolean("main", false),
                        )
                        when (r.first) { "add" -> added++; "update" -> upd++; else -> fail++ }
                    }.onFailure { fail++ }
                }
            }.onFailure { fail++ }
            val out = "导入完成：新增 $added · 去重更新 $upd · 失败 $fail · 用时 ${(System.currentTimeMillis()-t0)/1000}s"
            Log.i(TAG, "IMPORTMEM ⇒ $out")
            runCatching { File(app.filesDir, "last-import.txt").writeText(out + "\n") }
        }.start()
    }

    /** `--es phrase "尼法瑞"` ⇒ 打印编码结果（调编码器/Debug 用） */
    private fun runEncode(app: Context, intent: Intent) {
        val phrase = intent.getStringExtra("phrase") ?: ""
        Thread {
            val st = top.nephari.speech.KeywordEncoder.stats(app)
            val out = "[" + st + "] " + runCatching { top.nephari.speech.KeywordEncoder.encode(app, phrase) }
                .getOrElse { "失败：${it.message}" }
            Log.i(TAG, "ENCODE [$phrase] ⇒ $out")
            runCatching { File(app.filesDir, "last-encode.txt").appendText("$phrase\t$out\n") }
        }.start()
    }

    /**
     * ★★ 2026-10-17：在**沙盒里跑命令**，超时可调（默认 300 秒）——
     *   用来干 TEST_IGNITE 那 30 秒干不完的事（例如 `pip install pymupdf` 25MB）。
     * 用法：--es cmd "…" [--ei timeout 300000]
     */
    private fun runSandboxExec(app: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd") ?: ""
        val timeout = intent.getLongExtra("timeout", 300_000L)
        Thread {
            top.nephari.Prefs.init(app)
            val out = runCatching {
                top.nephari.priv.PrivilegeManager.init(app)
                val ign = top.nephari.priv.PrivilegeManager.startHelper()
                if (!ign.ok) return@runCatching "helper 没起来：${ign.output.take(200)}"
                val r = top.nephari.priv.PrivilegeManager.exec(cmd, timeout)
                "SANDBOX_EXEC code=${r.code} timedOut=${r.timedOut}\n--- out ---\n${r.out.takeLast(3000)}\n--- err ---\n${r.err.take(800)}"
            }.getOrElse { "失败：${it.javaClass.simpleName} ${it.message}" }
            Log.i(TAG, "TEST_EXEC_RESULT $out")
        }.start()
    }

    private fun runSetConnKey(app: Context, intent: Intent) {
        val base = intent.getStringExtra("base")?.trim().orEmpty()
        // ★ A6 实测用：--es id <连接 id> 精确指定（同 baseUrl 可能有好几条重复连接，按 baseUrl 取第一条会写错地方）
        val wantId = intent.getStringExtra("id")?.trim().orEmpty()
        val key = intent.getStringExtra("key")?.trim().orEmpty()
        // ★ A6 实测用：--es extra "k2,k3…" ⇒ 写备用密钥（走 ModelStore.setExtraKeys，与 UI 同一条路）
        val extras = (intent.getStringExtra("extra") ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        Thread {
            top.nephari.Prefs.init(app)
            val out = runCatching {
                val c = top.nephari.data.ModelStore.connections().firstOrNull {
                    if (wantId.isNotEmpty()) it.id == wantId
                    else it.baseUrl.contains(base, ignoreCase = true)
                }
                if (c != null) {
                    var updated = c.copy(apiKey = key, keyCount = extras.size + 1)
                    top.nephari.data.ModelStore.upsertConnection(updated)
                    if (extras.isNotEmpty()) {
                        val n = top.nephari.data.ModelStore.setExtraKeys(updated, extras)
                        updated = updated.copy(keyCount = n)
                        top.nephari.data.ModelStore.upsertConnection(updated)
                    }
                    "已写入：${c.name}（id=${c.id}）· 主 key 长度 ${key.length} · 备用 ${extras.size} 把 · keyCount=${updated.keyCount}"
                } else {
                    // 没有就建一条（百炼兼容端点）
                    val nc = top.nephari.data.Connection(
                        id = top.nephari.data.ModelStore.newConnectionId(),
                        name = "阿里云百炼",
                        baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
                        apiKey = key,
                        vendor = "阿里云百炼",
                    )
                    top.nephari.data.ModelStore.upsertConnection(nc)
                    "已新建连接：${nc.name}（${nc.baseUrl}）· key 长度 ${key.length}"
                }
            }.getOrElse { "失败：${it.message}" }
            Log.i(TAG, "SETCONNKEY ⇒ $out")
            runCatching { File(app.filesDir, "last-setconnkey.txt").writeText(out + "\n") }
        }.start()
    }

    private fun runDoc(app: Context, intent: Intent) {
        val path = intent.getStringExtra("path") ?: run {
            android.util.Log.w(TAG, "TEST_DOC 缺 --es path")
            return
        }
        Thread {
            val f = java.io.File(path)
            val r = top.nephari.engine.DocText.extractFile(f)
            android.util.Log.i(
                TAG,
                "TEST_DOC ${f.name} · 存在=${f.exists()} · 字节=${f.length()} · ok=${r.ok} · note=${r.note} · 前120字=" +
                    r.text.take(120).replace("\n", "⏎"),
            )
        }.start()
    }

    /**
     * ★★ r318：**root 点火诊断** —— 为什么 App 里 `Runtime.exec("su")` 报 EACCES。
     *   逐个试：相对 su / 绝对 /system/bin/su / sh -c 包一层 / 直接 exec magisk；
     *   把异常类名 + message + PATH 全打出来（真机才查得清）。
     */
    private fun runSuDiag(app: Context) {
        Thread {
            val sb = StringBuilder("{\n")
            sb.append("  \"uid\": ").append(android.os.Process.myUid()).append(",\n")
            sb.append("  \"selinux\": \"").append(esc(selinuxDomain())).append("\",\n")
            sb.append("  \"path\": \"").append(esc(System.getenv("PATH") ?: "")).append("\",\n")
            val tries = listOf(
                arrayOf("su", "-c", "id"),
                arrayOf("/system/bin/su", "-c", "id"),
                arrayOf("/system/bin/sh", "-c", "su -c id"),
                arrayOf("/system/bin/unshare", "--version"),
                arrayOf("/system/bin/magisk", "-v"),
            )
            sb.append("  \"tries\": [\n")
            tries.forEachIndexed { i, cmd ->
                val one = runCatching {
                    val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
                    val out = p.inputStream.bufferedReader().readText().take(300)
                    val rc = p.waitFor()
                    "ok rc=$rc out=" + out.trim().replace("\n", " ⏎ ")
                }.getOrElse { e -> "EX " + e.javaClass.simpleName + ": " + (e.message ?: "").take(160) }
                sb.append("    {\"cmd\": \"").append(esc(cmd.joinToString(" ")))
                    .append("\", \"result\": \"").append(esc(one)).append("\"}")
                if (i < tries.size - 1) sb.append(",")
                sb.append("\n")
            }
            sb.append("  ]\n}")
            val text = sb.toString()
            runCatching { File(app.filesDir, "last-su.json").writeText(text) }
            android.util.Log.i(TAG, "TEST_SU " + text.replace("\n", " "))
        }.start()
    }

    /**
     * ★★ su-inside-poc（增量 PoC，2026-11-27）：证明可砍掉自研 root helper（2512 行 HelperMain），
     * 改为在 App 进程内直接 `su`（不引 libsu，只用 ProcessBuilder）。
     * 只加新文件 + 加这一个调试入口，不改 HelperMain/HelperLauncher/PrivilegeManager/TierRouter。
     *
     *   adb -s 192.0.2.10:34789 shell am broadcast -n top.nephari/.priv.TestReceiver \
     *       -a top.nephari.TEST_SU_POC
     *
     * 验证：① 宿主 root 通道（长命 su vs 每条 su -c，含 5 条中位数延迟对比）
     *      ② 沙盒通道（busybox unshare -m --propagation private + chroot Debian rootfs，含拆除前后挂载对比）
     * 结果 → <filesDir>/last-su-poc.json（tag=NephosSuPoc）
     */
    private fun runSuPoc(app: Context, intent: Intent) {
        Thread {
            val out = org.json.JSONObject()
            val filesDir = app.filesDir.absolutePath
            val rootfs = File(app.filesDir, "rootfs").absolutePath
            try {
                // ---------- ① 宿主 root 通道 ----------
                val host = org.json.JSONObject()
                host.put("suAvailable", SuShell.suAvailable())
                host.put("busybox", SuShell.busybox() ?: "none")

                // (b) 每条命令一次 su -c
                val osId = SuShell.oneShot("id", 15_000)
                host.put("oneShot.id.rc", osId.exitCode)
                host.put("oneShot.id", osId.output.trim().replace('\n', ' '))
                val osLs = SuShell.oneShot("ls -la $filesDir | head -20", 15_000)
                host.put("oneShot.ls", osLs.output.trim().replace('\n', ' '))

                // (a) 长命 su 会话
                val shell = LineShell(SuShell.suArgv(), "host")
                val started = shell.start()
                host.put("persistent.started", started)
                if (started) {
                    val psId = shell.exec("id", 15_000)
                    host.put("persistent.id.rc", psId.exitCode)
                    host.put("persistent.id", psId.output.trim().replace('\n', ' '))
                    val psLs = shell.exec("ls -la $filesDir | head -20", 15_000)
                    host.put("persistent.ls", psLs.output.trim().replace('\n', ' '))
                } else {
                    host.put("persistent.fail", shell.deadReason)
                }

                // 延迟对比：各 5 条取中位数
                val psLat = if (started) SuShell.benchPersistent(shell, 5) else emptyList()
                val osLat = SuShell.benchOneShot(5)
                host.put("lat.persistent.ms", org.json.JSONArray(psLat))
                host.put("lat.persistent.median", if (psLat.isNotEmpty()) SuShell.median(psLat) else -1L)
                host.put("lat.oneShot.ms", org.json.JSONArray(osLat))
                host.put("lat.oneShot.median", if (osLat.isNotEmpty()) SuShell.median(osLat) else -1L)
                if (started) shell.close()
                out.put("host", host)

                // ---------- ② 沙盒通道 ----------
                val sbx = org.json.JSONObject()
                val bb = SuShell.busybox()
                // ★ 宿主 mountinfo 基线（拆除前后对比：证明独立 mount ns 没留残渣）
                val hostBefore = SuShell.oneShot("cat /proc/self/mountinfo | wc -l", 15_000).output.trim()
                sbx.put("hostMountinfo.before", hostBefore)
                if (bb == null) {
                    sbx.put("error", "no busybox（unshare 必须用 busybox，toybox 切不断 mount 传播）")
                } else {
                    sbx.put("busybox", bb)
                    val sandbox = SandboxShell(rootfs, filesDir)
                    val ok = sandbox.setup(bb)
                    sbx.put("setup", ok)
                    if (ok) {
                        val sbId = sandbox.exec("id", 15_000)
                        sbx.put("id", sbId.output.trim().replace('\n', ' '))
                        val sbUn = sandbox.exec("uname -a; echo ---; cat /etc/os-release 2>/dev/null | head -3; echo ---; ls /", 20_000)
                        sbx.put("unameLs", sbUn.output.trim().replace('\n', ' '))
                        val sbMnt = sandbox.exec("cat /proc/mounts | cut -d' ' -f2 | tr '\\n' ' '", 15_000)
                        sbx.put("sbx.mountpoints", sbMnt.output.trim())
                        sbx.put("sbx.dev", sandbox.exec("ls /dev | tr '\\n' ' '", 10_000).output.trim())
                        sbx.put("sbx.dataEmpty", sandbox.exec("ls -A /data | wc -l", 10_000).output.trim())
                        sbx.put("sbx.systemIsAndroid",
                            sandbox.exec("grep -c ro.build.version.sdk /system/build.prop", 10_000).output.trim())
                        sbx.put("sbx.uid0", sandbox.exec("id -u", 10_000).output.trim())
                        sbx.put("sbx.attr", sandbox.exec("cat /proc/self/attr/current", 10_000).output.trim())
                        sbx.put("mountinfo.sandbox", sandbox.mountInfoCount())
                    }
                    val clean = sandbox.teardown()
                    sbx.put("teardownClean", clean)
                    sbx.put("hostMountinfo.after", SuShell.oneShot("cat /proc/self/mountinfo | wc -l", 15_000).output.trim())
                    sbx.put("hostResidue(rootfs)",
                        SuShell.oneShot("grep -c '$rootfs' /proc/self/mountinfo || true", 15_000).output.trim())
                }
                out.put("sandbox", sbx)
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(SuShell.TAG, "SU_POC ⇒ $text")
            runCatching { File(app.filesDir, "last-su-poc.json").writeText(text + "\n") }
        }.start()
    }

    private fun runPref(app: Context, intent: Intent) {
        top.nephari.Prefs.init(app)
        val op = intent.getStringExtra("op")?.trim()?.lowercase().orEmpty()
        val v = intent.getIntExtra("v", Int.MIN_VALUE)
        val bv = intent.getBooleanExtra("v", false)
        val line = when (op) {
            "" -> "TEST_PREF 读：" + top.nephari.Prefs.dumpCompress() +
                " ｜ 实际窗口=" + top.nephari.engine.ContextWindow.forModel(top.nephari.Prefs.model) +
                "（来源：" + top.nephari.engine.ContextWindow.sourceOf(top.nephari.Prefs.model) + "）"
            // ★ 回执 §五②：支持按比例设窗口 --es ratio 0.9 ⇒ 窗口 = 当前 prompt ÷ 0.9
            //   （走 Prefs 现成的 setter ✓ 绝不开任意键写口 ✗）
            "window" -> {
                val ratio = intent.getStringExtra("ratio")?.trim()?.toDoubleOrNull()
                when {
                    ratio != null -> {
                        val used = top.nephari.engine.HistoryCompressor.lastPromptTokens
                        when {
                            ratio <= 0.0 || ratio >= 1.0 ->
                                "✗ ratio 要在 (0, 1) 之间（例 0.9 = 让当前 prompt 占窗口的 90%）"
                            used <= 0 ->
                                "✗ 还没拿到 usage（先随便发一轮）⇒ ratio 算不出窗口"
                            else -> {
                                val win = (used / ratio).toInt().coerceAtLeast(1)
                                top.nephari.Prefs.testSetWindowOverride(win)
                                "✓ 窗口覆盖=$win（= 当前 prompt $used ÷ $ratio）"
                            }
                        }
                    }
                    v != Int.MIN_VALUE -> {
                        top.nephari.Prefs.testSetWindowOverride(v); "✓ 窗口覆盖=$v（0=自动）"
                    }
                    else -> "✗ 要 --ei v <整数>（0=回自动）或 --es ratio <0~1，如 0.9>"
                }
            }
            "auto" -> { top.nephari.Prefs.testSetCompressAuto(bv); "✓ 自动压缩开关=$bv" }
            "warn" -> { top.nephari.Prefs.testSetWarnEnabled(bv); "✓ 提醒开关=$bv" }
            "turns" -> {
                val w = intent.getIntExtra("warn", 20); val a = intent.getIntExtra("auto", 30)
                top.nephari.Prefs.testSetCompressTurns(w, a); "✓ 轮线 提醒=$w 自动=$a"
            }
            "tokens" -> {
                val r = intent.getIntExtra("reserve", 16384)
                val s = intent.getIntExtra("soft", 4000)
                val k = intent.getIntExtra("keep", 20000)
                top.nephari.Prefs.testSetCompressTokens(r, s, k); "✓ token 线 reserve=$r soft=$s keep=$k"
            }
            "reset" -> { top.nephari.Prefs.testResetCompress(); "✓ 已清回默认" }
            else -> "✗ 不认识的 op：$op（可用：window/auto/warn/turns/tokens/reset，留空=读）"
        }
        Log.i(TAG, line)
        Log.i(TAG, "TEST_PREF 现状：" + top.nephari.Prefs.dumpCompress())
    }

    /** ① root 档：点火助手 + 自检（老入口，行为不变） */
    private fun runIgnite(app: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")
        Log.i(TAG, "TEST_IGNITE 收到（cmd=${cmd ?: "-"}）")

        // onReceive 不能阻塞主线程 → 甩到后台线程
        Thread {
            PrivilegeManager.init(app)      // ★ 测试入口是独立于 Activity 的入口，必须自己 init
            top.nephari.Prefs.init(app)     // ★★ 2026-10-17：Prefs 也要 init（否则沙盒请求里读设置直接 lateinit 崩）
            val t0 = System.currentTimeMillis()
            val ignite = PrivilegeManager.startHelper()
            val sb = StringBuilder()
            sb.append("{\n")
            sb.append("  \"ts\": ").append(System.currentTimeMillis()).append(",\n")
            sb.append("  \"ignite_ok\": ").append(ignite.ok).append(",\n")
            sb.append("  \"ignite_ms\": ").append(ignite.ms).append(",\n")
            sb.append("  \"state\": \"").append(PrivilegeManager.state.name).append("\",\n")
            sb.append("  \"ignite_output\": \"").append(esc(ignite.output.take(1500))).append("\",\n")

            val chroot = PrivilegeManager.chrootStatus()
            sb.append("  \"chroot_ok\": ").append(chroot.ok).append(",\n")
            sb.append("  \"chroot_data\": \"").append(esc((chroot.data ?: chroot.error ?: "").take(1200))).append("\",\n")

            if (!cmd.isNullOrBlank()) {
                val r = PrivilegeManager.exec(cmd, 30_000L)
                sb.append("  \"exec_code\": ").append(r.code).append(",\n")
                sb.append("  \"exec_timed_out\": ").append(r.timedOut).append(",\n")
                sb.append("  \"exec_out\": \"").append(esc(r.out.take(2000))).append("\",\n")
                sb.append("  \"exec_err\": \"").append(esc(r.err.take(500))).append("\",\n")
            }
            sb.append("  \"total_ms\": ").append(System.currentTimeMillis() - t0).append("\n}")
            val text = sb.toString()

            runCatching { File(app.filesDir, "last-test.json").writeText(text) }
            Log.i(TAG, "TEST_RESULT " + text.replace("\n", " "))
        }.start()
    }

    /**
     * ② 裸装档：**App 真身**里跑 proot（uid = App 自己，域 = untrusted_app）。
     * 这就是「裸装档成立」的最后一块拼图 —— 之前 `run-as` 只保真了 uid。
     */
    private fun runProot(app: Context, intent: Intent) {
        val cmd = intent.getStringExtra("cmd")
            ?: "echo PROOT-OK; cat /etc/debian_version; uname -m; whoami"
        val verbose = intent.getStringExtra("verbose")      // proot 自己的调试输出（-1..9）
        Log.i(TAG, "TEST_PROOT 收到（cmd=$cmd verbose=${verbose ?: "-"}）")

        Thread {
            val t0 = System.currentTimeMillis()
            val caps = Executors.caps(app)
            val proot = ProotExecutor.prootFile(app)
            val loader = ProotExecutor.loaderFile(app)
            Log.i(TAG, "TEST_PROOT 前置：uid=${android.os.Process.myUid()} selinux=${selinuxDomain()} caps=${caps.summary()} " +
                "proot=${proot.absolutePath} 在=${proot.exists()} loader在=${loader.exists()} " +
                "rootfs=${ProotExecutor.rootfsReady(app)}")

            // ① proot 自身跑不跑得起来（不碰 rootfs）
            val self = ProotExecutor.selfTest(app)

            // ② 沙盒里真跑一条。env 形如 "PROOT_NO_SECCOMP=1,PROOT_VERBOSE=2"
            //    guest 非空时**直接跑那个 guest 程序**（不走 /bin/sh）—— 静态探针实验用
            val env = parseEnv(intent.getStringExtra("env"))
                .toMutableMap()
                .apply { if (!verbose.isNullOrBlank()) put("PROOT_VERBOSE", verbose) }
            val guest = intent.getStringExtra("guest")
            // 给 guest 的额外参数：用 '|' 分隔（免去 shell 引号地狱），如
            //   --es guest /lib/ld-linux-aarch64.so.1 --es gargs "/bin/sh|-c|echo ok"
            val gargs = intent.getStringExtra("gargs")?.split("@@")?.filter { it.isNotEmpty() } ?: emptyList()
            // ⚠️ 分隔符别用 '|'：实测 adb shell 会把它当管道吃掉（参数传不全）
            if (!guest.isNullOrBlank()) Log.i(TAG, "TEST_PROOT 走 guest 模式：$guest ${gargs.joinToString(" ")}")
            val r = ProotExecutor.run(app, cmd, 60_000, extraEnv = env,
                workDir = if (intent.getStringExtra("cwd") == "files") app.filesDir else null,
                guestCmd = guest?.takeIf { it.isNotBlank() },
                guestArgs = gargs)

            val sb = StringBuilder()
            sb.append("{\n")
            sb.append("  \"ts\": ").append(System.currentTimeMillis()).append(",\n")
            sb.append("  \"uid\": ").append(android.os.Process.myUid()).append(",\n")
            sb.append("  \"selinux\": \"").append(esc(selinuxDomain())).append("\",\n")
            sb.append("  \"caps\": \"").append(esc(caps.summary())).append("\",\n")
            sb.append("  \"proot\": \"").append(esc(proot.absolutePath)).append("\",\n")
            sb.append("  \"proot_exists\": ").append(proot.exists()).append(",\n")
            sb.append("  \"loader_exists\": ").append(loader.exists()).append(",\n")
            sb.append("  \"rootfs_ready\": ").append(ProotExecutor.rootfsReady(app)).append(",\n")
            sb.append("  \"self_rc\": ").append(self.code).append(",\n")
            sb.append("  \"self_out\": \"").append(esc(self.out.take(500))).append("\",\n")
            sb.append("  \"self_err\": \"").append(esc(self.err.take(500))).append("\",\n")
            sb.append("  \"env\": \"").append(esc(env.entries.joinToString(",") { "${it.key}=${it.value}" })).append("\",\n")
            sb.append("  \"cwd\": \"").append(if (intent.getStringExtra("cwd") == "files") "files" else "inherit").append("\",\n")
            sb.append("  \"guest\": \"").append(esc(guest ?: "-")).append("\",\n")
            sb.append("  \"gargs\": \"").append(esc(gargs.joinToString(" "))).append("\",\n")
            sb.append("  \"cmd\": \"").append(esc(cmd)).append("\",\n")
            sb.append("  \"rc\": ").append(r.code).append(",\n")
            sb.append("  \"stdout\": \"").append(esc(r.out.take(3000))).append("\",\n")
            sb.append("  \"stderr\": \"").append(esc(r.err.take(2000))).append("\",\n")
            sb.append("  \"total_ms\": ").append(System.currentTimeMillis() - t0).append("\n}")
            val text = sb.toString()

            runCatching { File(app.filesDir, "last-proot.json").writeText(text) }
            // 全量落地（不截断）：verbose 时用来定位到底哪个 syscall 被拦
            runCatching { File(app.filesDir, "last-proot.out").writeText(r.out) }
            runCatching { File(app.filesDir, "last-proot.err").writeText(r.err) }
            Log.i(TAG, "TEST_PROOT_RESULT " + text.replace("\n", " "))
        }.start()
    }

    /** 解析 `--es env "K=V,K2=V2"`（逗号或分号分隔） */
    /**
     * 记忆层验证钩子（不需要模型 key 就能验）：
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_MEM --es op write --es text "..."
     *   op = write / search / update / delete / list / health / dup
     */
    private fun runMem(app: Context, intent: Intent) {
        top.nephari.memory.MemoryStore.init(app)
        top.nephari.data.UsageStore.init(app)            // ★ B1/B2：usage 记账落库（钩子路径也要有）
        top.nephari.Prefs.init(app)                      // ★ embedding 来源/云端配置都在 Prefs
        val op = intent.getStringExtra("op") ?: "health"
        val text = intent.getStringExtra("text") ?: ""
        val id = intent.getLongExtra("id", -1L)
        val result: String = when (op) {
            // ── 45 号：embedding 来源（内置/云端）+ 测试云端（adb 侧排障用；★ 不进任何 key）──
            "embinfo" -> top.nephari.memory.EmbeddingSource.describe(app)
            "reload" -> {
                bg(app, op) { top.nephari.memory.EmbeddingSource.apply(app) + " ｜" + top.nephari.memory.EmbeddingSource.describe(app) }
                "已后台重装 embedder（结果看 last-mem.json）"
            }
            "setsrc" -> {
                val s = (intent.getStringExtra("src") ?: "local").lowercase()
                top.nephari.Prefs.embedSource = if (s == "cloud") top.nephari.EmbedSource.CLOUD
                                                else top.nephari.EmbedSource.LOCAL
                bg(app, op) { top.nephari.memory.EmbeddingSource.apply(app) + " ｜" + top.nephari.memory.EmbeddingSource.describe(app) }
                "已将 embedding 来源置为 $s（后台重装 embedder）"
            }
            // ★ 仅测试：把某条记忆的向量身份改成另一个模型 —— 没真 key 时也能实测
            //  「旧身份的向量不参与 + ensureVectors 能重算」
            "stampvec" -> {
                val mid = intent.getStringExtra("model") ?: "sim-other-model"
                val mdim = intent.getLongExtra("dim", 1024L).toInt()
                val rid = intent.getLongExtra("id", -1L)
                val n = top.nephari.memory.MemoryStore.stampVectorForTest(mid, mdim, rid)
                "已把 $n 条的向量身份改为 $mid/$mdim（模拟换模型，仅测试）"
            }
            // ★★ apiKey 不从命令行进：从文件读（adb push 到 App 外部目录）⇒ 读完即删，
            //    之后只活在 Prefs 一处。日志里永远只有「已设(******)」。
            "setcloud" -> {
                val base = intent.getStringExtra("base") ?: ""
                val model = intent.getStringExtra("model") ?: ""
                val kf = intent.getStringExtra("keyfile")
                    ?: java.io.File(app.getExternalFilesDir(null), "nephari-emb-key.txt").absolutePath
                val f = java.io.File(kf)
                val key = if (f.isFile()) f.readText().trim() else ""
                if (f.isFile()) f.delete()               // ★ 读完就删（磁盘只留 Prefs 一处）
                top.nephari.Prefs.setEmbedEndpoint(base, key, model)
                "云端接入点已存：base=" + base.ifBlank { "-" } + " model=" + model.ifBlank { "-" } +
                    " key=" + (if (key.isBlank()) "无" else "已设(******)") + " ⇒ 测通状态已作废，需重测"
            }
            "testcloud" -> {
                bg(app, op) {
                    val t = top.nephari.memory.EmbeddingSource.testCloud(
                        top.nephari.Prefs.embedBase, top.nephari.Prefs.embedKey, top.nephari.Prefs.embedModel)
                    val re = top.nephari.memory.EmbeddingSource.apply(app)
                    (if (t.ok) "测通 ✓ dim=${t.dim}" else "测通失败 ✗ ${t.reason}") +
                        " ｜重装=$re ｜" + top.nephari.memory.EmbeddingSource.describe(app)
                }
                "测试云端已启后台（结果看 last-mem.json / logcat NephariEmb）"
            }
            "download" -> {
                // ★ 下载是阻塞 I/O —— 广播的 onReceive 跑在主线程，必须离开主线程
                //   （App 里的下载入口同理：一律后台线程）
                Thread {
                    val r = top.nephari.memory.ModelStore.download(app) { p, got, total ->
                        if (p % 20 == 0) Log.i(TAG, "模型下载 $p%（$got/$total）")
                    }
                    val msg = r + " ｜" + top.nephari.memory.ModelStore.describe(app)
                    runCatching {
                        java.io.File(app.filesDir, "last-mem.json").writeText(
                            org.json.JSONObject().apply { put("op", "download"); put("result", msg) }.toString())
                    }
                    Log.i(TAG, "TEST_MEM download → $msg")
                }.start()
                "下载已启后台（进度看日志 NephariModel）"
            }
            "vec" -> {
                val e = top.nephari.memory.OnnxEmbedder(app)
                if (!e.load()) "模型未就绪：" + top.nephari.memory.ModelStore.describe(app)
                else {
                    val v = e.embed(text.ifEmpty { "示例用户的金毛叫什么" })
                    if (v == null) "推理失败（会退回关键词）"
                    else "嵌入 OK：维度=${v.size} 前3=%s 模=%s".format(
                        v.take(3).joinToString(",") { "%.3f".format(it) },
                        "%.4f".format(kotlin.math.sqrt(v.sumOf { (it * it).toDouble() })))
                }
            }
            // ★ r85：**向量对拍导出**（评审 50 —— tokenizer 对拍只证了前半段）
            //   逐行：ids + 向量（都落盘）⇒ 拿同样的 ids 在 Python 里跑同一个 int8 ONNX,
            //   就只验「池化 / 归一化」这一段（把 tokenizer 从等式里拿掉）
            "vecfile" -> {
                val path = intent.getStringExtra("path") ?: (app.filesDir.absolutePath + "/vec-corpus.txt")
                bg(app, op) {
                    val e = top.nephari.memory.OnnxEmbedder(app)
                    if (!e.load()) "模型未就绪：" + top.nephari.memory.ModelStore.describe(app)
                    else {
                        val arr = org.json.JSONArray()
                        java.io.File(path).readLines().filter { it.isNotEmpty() }.forEachIndexed { i, line ->
                            // ids 自己编一遍（maxLen=512，与 embed 内部一致）
                            val (ids, _) = top.nephari.memory.NephariWordPiece.encode(line, 512)
                            val v = e.embed(line)
                            arr.put(org.json.JSONObject().apply {
                                put("i", i); put("text", line)
                                put("ids", org.json.JSONArray(ids.toList()))
                                put("vec", v?.let { vv -> org.json.JSONArray(vv.map { it.toDouble() }) }
                                    ?: org.json.JSONArray())
                            })
                        }
                        java.io.File(app.filesDir, "last-vec.json").writeText(arr.toString())
                        "向量对拍导出 ${arr.length()} 条 → files/last-vec.json（源 $path）"
                    }
                }
                "向量导出已启后台（结果看 last-vec.json / logcat NephariMem）"
            }
            // ★ r86：**预热（造热库）** —— 重放真实提问，让 `touch()` 自己把 hits 养起来（允许 touch）
            //   为什么这么造：真实 `hits` 分布是“被检索得多 ⇒ 排得前 ⇒ 更容易被命中”自然长出来的，
            //   不是人为摊出来的（评审 51 §四：实验条件要和上线条件同形）。
            //   跑完把 hits 分布写 last-prime.json —— **分布要和真库对得上才算合格的热库**。
            "prime" -> {
                val path = intent.getStringExtra("path") ?: (app.filesDir.absolutePath + "/prime-corpus.txt")
                val k = if (intent.hasExtra("k")) intent.getIntExtra("k", 10) else 8
                bg(app, op) {
                    val qs = java.io.File(path).readLines().map { it.trim() }.filter { it.isNotEmpty() }
                    var n = 0
                    for (q in qs) { top.nephari.memory.MemoryStore.search(q, limit = k); n++ }
                    val all = top.nephari.memory.MemoryStore.listAll(500).sortedBy { it.id }
                    val hits = all.map { it.hits }.sortedDescending()
                    val atCap = hits.count { it >= 10 }
                    val out = org.json.JSONObject().apply {
                        put("queries", n); put("k", k); put("note", "预热阶段：允许 touch")
                        put("hitsDesc", org.json.JSONArray(hits))
                        put("max", hits.firstOrNull() ?: 0)
                        put("median", if (hits.isEmpty()) 0 else hits[hits.size / 2])
                        put("sumHits", hits.sum())
                        put("atCap", atCap)          // ★ 已经顶到 min(hits,10) 上限的条数
                        put("total", hits.size)
                    }
                    java.io.File(app.filesDir, "last-prime.json").writeText(out.toString())
                    "预热完成：$n 条查询 ⇒ hits=$hits（顶上限 $atCap/${hits.size}）"
                }
                "预热已启后台（结果看 last-prime.json / logcat NephariMem）"
            }
            // ★ r88：验证「检索条数」真是可配项（默认 10）——改完不用重发版
            "setlimit" -> {
                val n = intent.getIntExtra("n", -1)
                if (n <= 0) "当前检索条数 = ${top.nephari.Prefs.searchLimit}（要改：--ei n 12）"
                else { top.nephari.Prefs.searchLimit = n; "检索条数已设为 ${top.nephari.Prefs.searchLimit}" }
            }
            // ★ G2：会话级模型覆盖（自检 + 设置）—— 不传 model 就只回报当前解析结果
            "convmodel" -> {
                val c = intent.getLongExtra("conv", -1L)
                if (c <= 0) "用法：--ei conv <会话id> [--es model <模型名>]"
                else {
                    val m = intent.getStringExtra("model")
                    if (m == null) "conv=$c ⇒ 模型=${top.nephari.Prefs.modelForConv(c)}（来源=${top.nephari.Prefs.modelSourceForConv(c)}）"
                    else {
                        top.nephari.Prefs.setConvModel(c, m)
                        "conv=$c ⇒ 已覆盖为「${top.nephari.Prefs.modelForConv(c)}」（来源=${top.nephari.Prefs.modelSourceForConv(c)}）"
                    }
                }
            }
            // ★ 测试钩子：切主题档（**走 UiState** ⇒ 真机上能看过渡动画）
            //   用途：MIUI 不给 `adb shell input` 权限时，验“主题切换有过渡”不必点屏幕
            "theme" -> {
                val m = intent.getIntExtra("mode", -1)
                if (m < 0) "当前主题档=${top.nephari.ui.ThemeStore.current.mode}（0跟随/1常暗/2常亮）"
                else {
                    top.nephari.Prefs.darkMode = m
                    top.nephari.ui.ThemeStore.patch { it.copy(mode = m) }   // ★ r224：主题配置统一进 ThemeStore
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        top.nephari.ui.UiState.darkMode = m
                    }
                    "主题档已设为 $m —— UI 会走过渡"
                }
            }
            // ★ G2：主动探测能力位（**和 UI 的「测试」按钮走同一个函数** —— 纪律十③：钩子不另走一条路）
            //   用法：--es op probe [--es role VISION|CHAT] [--es model <模型名>]
            //   ⚠️ 探测要联网 ⇒ **必须起线程**（主线程发网络会 NetworkOnMainThreadException）
            "probe" -> {
                val roleName = intent.getStringExtra("role") ?: "CHAT"
                // ★ 必须自己 init —— 广播可能冷启动进程（当年 bench 钩子就栽在这：runMem 有、runBench 没有）
                top.nephari.Prefs.init(app)
                top.nephari.data.CapabilityStore.init(app)
                Thread {
                    val r = runCatching { top.nephari.ModelRole.valueOf(roleName.uppercase()) }
                        .getOrElse { top.nephari.ModelRole.CHAT }
                    val ep = top.nephari.Prefs.endpointFor(r)
                    val out = if (ep == null) "probe：没有可用接入点（主模型没配？）"
                    else {
                        val m = intent.getStringExtra("model")?.takeIf { it.isNotBlank() } ?: ep.model
                        val res = top.nephari.engine.VisionProbe.probeAndStore(
                            top.nephari.data.CapabilityStore.providerKey(ep.baseUrl), ep.baseUrl, ep.apiKey, m,
                        )
                        "probe[${r.name}/$m] ${res.state}：${res.detail}"
                    }
                    Log.i(TAG, "TEST_MEM probe → $out")
                }.start()
                "probe 已开跑（结果看日志：TEST_MEM probe → …）"
            }
            // ★ G2：看当前主模型的能力位（含**内置声明种子表**的兜底）
            //   用法：--es op cap [--es model <模型名>]（不联网，不用 key）
            "cap" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.CapabilityStore.init(app)
                val host = top.nephari.data.CapabilityStore.providerKey(top.nephari.Prefs.baseUrl)
                val m = intent.getStringExtra("model")?.takeIf { it.isNotBlank() } ?: top.nephari.Prefs.model
                val out = top.nephari.data.Capability.entries.joinToString("｜") { c ->
                    val v = top.nephari.data.CapabilityStore.get(host, top.nephari.Prefs.baseUrl, m, c)
                    "${c.key}=" + (v?.let { (if (it.value) "支持" else "不支持") + "(" + it.sourceLabel + ")" } ?: "未测")
                }
                "cap[$host/$m] $out"
            }
            // ★ G3：看图回落链判定（**不联网、不用 key**）
            //   用法：--es op vroute [--el conv <会话id>]
            "vroute" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.CapabilityStore.init(app)
                val c = intent.getLongExtra("conv", 0L)
                val r = top.nephari.engine.VisionRouter.resolve(c)
                "vroute[conv=$c] ${r.who}：${r.why}" + (if (r.ep != null) " ⇒ 实际用 ${r.ep.model}" else "")
            }
            // ★ G3 默认值②：图片预处理自检（缩到**最长边 1568 · JPEG 85**）
            //   用法：--es op imgprep --es file <路径>（应用私有目录可直接给文件名）
            "imgprep" -> {
                val p = intent.getStringExtra("file") ?: ""
                if (p.isBlank()) "用法：--es file <图片路径>"
                else {
                    val f = java.io.File(p)
                    val full = if (f.isAbsolute) p else java.io.File(app.filesDir, p).absolutePath
                    if (java.io.File(full).length() <= 0) "读不了：$full"
                    else top.nephari.engine.ImagePrep.report(full)
                }
            }
            // ★ G3 验证用①：从**应用私有目录里的 JSON** 读配置并写入（**值不进命令行/日志、不回显 key**）
            //   文件：{"main":{base,key,model},"vision":{base,key,model}}
            //   用法：--es op setcfg [--es file _cfg.json] [--es clearvision true]
            "setcfg" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.CapabilityStore.init(app)
                top.nephari.data.SearchStore.init(app)   // ★ 漏了它 ⇒ 搜索段的写入会被 save() 静默丢弃（假成功）
                val name = intent.getStringExtra("file") ?: "_cfg.json"
                val f = java.io.File(app.filesDir, name)
                val parts = mutableListOf<String>()
                if (f.exists()) {
                    val o = org.json.JSONObject(f.readText())
                    o.optJSONObject("main")?.let { m ->
                        if (m.has("base")) top.nephari.Prefs.baseUrl = m.getString("base")
                        if (m.has("key")) top.nephari.Prefs.apiKey = m.getString("key")
                        if (m.has("model")) top.nephari.Prefs.model = m.getString("model")
                        parts += "main=${top.nephari.Prefs.model}@${top.nephari.Prefs.baseUrl}｜key=" +
                            (if (top.nephari.Prefs.apiKey.isBlank()) "空" else "已设(不回显)")
                    }
                    o.optJSONObject("vision")?.let { v ->
                        // ★ 走与 UI 编辑弹窗**同一个** API（纪律十③：钩子不另走一条路）
                        top.nephari.Prefs.setRole(
                            top.nephari.ModelRole.VISION,
                            v.optString("model"), v.optString("base"), v.optString("key"),
                        )
                        parts += "vision=${v.optString("model")}@" + v.optString("base").ifBlank { "(用主配置)" }
                    }
                    // ★ G4：搜索槽位表（每家一个键；值不回显）
                    //   {"search":{"count":10,"bocha":{"key":"…","enabled":true}}}
                    o.optJSONObject("search")?.let { s ->
                        if (s.has("count")) top.nephari.data.SearchStore.resultCount = s.getInt("count")
                        s.keys().forEach { id ->
                            if (id != "count") {
                                s.optJSONObject(id)?.let { p ->
                                    top.nephari.data.SearchStore.patch(
                                        id,
                                        p.optString("base").takeIf { it.isNotBlank() },
                                        p.optString("key").takeIf { it.isNotBlank() },
                                        if (p.has("enabled")) p.getBoolean("enabled") else null,
                                        p.optString("label").takeIf { it.isNotBlank() },   // ★ 自定义：显示名
                                        p.optString("kind").takeIf { it.isNotBlank() },    // ★ 形状（bocha/searxng）
                                        p.optString("shape").takeIf { it.isNotBlank() },   // ★ 返回形态（检索派/答案派）
                                        if (p.has("shareKeyConn")) p.optString("shareKeyConn") else null,  // ★ 共用模型 key
                                        p.optString("user").takeIf { it.isNotBlank() },     // ★ Basic 的用户名（密码走 key；★ 认证方式自动判定）
                                        p.optBoolean("clear", false),                        // ★ clear=true ⇒ 清空 key/user（能干净地验"没密码"那条）
                                    )
                                    // ★ 按**存储的真实状态**报：先看"这条在不在存储里"，再看凭据
                                    //   （之前把"有这条"错写成"这条的 key 非空"⇒ 自定义/免认证条目被误报"没落盘"）
                                    val stored = top.nephari.data.SearchStore.all().firstOrNull { it.id == id }
                                    parts += "search.$id=" + when {
                                        stored == null -> "⚠️没落盘（init 未调？）"
                                        p.optString("key").isNotBlank() -> "key已落盘(不回显)"
                                        stored.user.isNotBlank() -> "已落盘(用户名${stored.user})"
                                        else -> "已落盘(无凭据)"
                                    }
                                }
                            }
                        }
                    }
                    f.delete()   // ★ 用完立即删（别把 key 留在磁盘上）
                } else parts += "找不到 $name"
                if (intent.getStringExtra("clearvision") == "true") {
                    top.nephari.Prefs.setRole(top.nephari.ModelRole.VISION, "", "", "")
                    parts += "vision=已清空"
                }
                // ★ 评审：**探针自己也要自检** —— 喂"已知为真"（必存在的预设）与"已知为假"（必不存在的 id）各一次
                val selfTrue = top.nephari.data.SearchStore.all().any { it.id == "bocha" }
                val selfFalse = top.nephari.data.SearchStore.all().none { it.id == "__probe_nope__" }
                parts += if (selfTrue && selfFalse) "探针自检✓" else "探针自检✗(真=$selfTrue 假=$selfFalse)"
                "setcfg OK ⇒ " + parts.joinToString("｜")
            }
            // ★ G3 验证用②：**用内置那张已知图（K7Q）真跑一轮** ⇒ 验图片通路 + 回落链 + 转述标记
            //   用法：--es op vturn [--es text "…"] [--el conv 0]
            // ★ B1/B2 验收：**纯文本跑一轮**（连续多轮看缓存命中 + 记忆块指纹）
            //   用法：--es op chat --es text 你好 --el conv <id>
            //   ★ 纵向判据（回执 58 §二①）：--es text "第一句|第二句|…" ⇒ **同一会话连跑多轮**
            "chat" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.CapabilityStore.init(app)
                top.nephari.engine.AgentEngine.init(app)
                val text = intent.getStringExtra("text") ?: "你好"
                val conv = intent.getLongExtra("conv", 0L)
                val turns = text.split("|").map { it.trim() }.filter { it.isNotEmpty() }
                Thread {
                    val s = top.nephari.engine.AgentEngine.newSession(convId = conv)
                    turns.forEachIndexed { i, t ->
                        Log.i(TAG, "TEST_MEM chat → 第${i + 1}/${turns.size}轮：$t")
                        s.send(t, emptyList()) { e ->
                            when (e) {
                                is top.nephari.engine.AgentEvent.AssistantDone ->
                                    Log.i(TAG, "TEST_MEM chat → 第${i + 1}轮答复：${e.fullText.take(150)}")
                                is top.nephari.engine.AgentEvent.Failed ->
                                    Log.i(TAG, "TEST_MEM chat → 第${i + 1}轮失败：${e.message}")
                                else -> {}
                            }
                        }
                    }
                    Log.i(TAG, "TEST_MEM chat → 收尾（共 ${turns.size} 轮）")
                }.start()
                "chat 已开跑（conv=$conv，${turns.size} 轮）"
            }
            // ★★ 2026-10-17（PDF 识图退路）：抽字 + 渲染自检
            //   用法：--es op pdftest --es path <pdf 路径>
            "pdftest" -> {
                top.nephari.Prefs.init(app)
                val path = intent.getStringExtra("path")?.trim().orEmpty()
                if (path.isBlank()) "用法：--es path <pdf>"
                else {
                    Thread {
                        val out = runCatching {
                            val f = java.io.File(path)
                            val ex = top.nephari.engine.DocText.extractFile(f)
                            val pages = top.nephari.engine.PdfRender.pageCount(f)
                            val r = top.nephari.engine.PdfRender.render(f)
                            "pdftest ⇒ 文本ok=${ex.ok} 字数=${ex.text.length} 页数=$pages 渲染=${r.pages.size} 字节=${r.pages.joinToString(",") { it.size.toString() }} · ${r.note}"
                        }.getOrElse { "失败：${it.javaClass.simpleName} ${it.message}" }
                        Log.i(TAG, out)
                    }.start()
                    "pdftest 已开跑"
                }
            }
            // ★★ 2026-10-17：按 tags 子串清记忆（测试数据清理用；只删自己 owner 的）
            //   用法：--es op memdel --es tag 知识库:运维手册.txt
            "memdel" -> {
                top.nephari.Prefs.init(app)
                top.nephari.memory.MemoryStore.init(app)
                val tag = intent.getStringExtra("tag")?.trim().orEmpty()
                if (tag.isBlank()) "用法：--es tag <标签子串>"
                else {
                    Thread {
                        val out = runCatching {
                            val hits = top.nephari.memory.MemoryStore.listAll(500)
                                .filter { it.tags.contains(tag, ignoreCase = true) }
                            var n = 0
                            hits.forEach { m -> if (top.nephari.memory.MemoryStore.delete(m.id)) n++ }
                            "memdel ⇒ 命中 ${hits.size} 条，删除 $n 条（tag=$tag）"
                        }.getOrElse { "失败：${it.message}" }
                        Log.i(TAG, out)
                    }.start()
                    "memdel 已开跑"
                }
            }
            // ★★ 2026-10-18：删 MCP 服务器（测试收尾用）—— --ei id N 或 --es all 1
            "mcpdel" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.McpRepo.init(app)
                val id = intent.getLongExtra("id", 0L)
                val all = (intent.getStringExtra("all") ?: "") == "1"
                val out = runCatching {
                    val ids = if (all) top.nephari.data.McpRepo.list().map { it.id } else listOf(id)
                    var n = 0
                    ids.forEach { i -> if (top.nephari.data.McpRepo.delete(i) > 0) n++ }
                    "mcpdel ⇒ 删除 $n 条（剩余 ${top.nephari.data.McpRepo.list().size} 条）"
                }.getOrElse { "失败：${it.message}" }
                Log.i(TAG, out)
                out
            }
            // ★★ 2026-10-18：加/更新一条 MCP 服务器并连一次
            //   用法：--es op mcpadd --es name home --es url http://192.0.2.10:8760/mcp
            "mcpadd" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.McpRepo.init(app)
                top.nephari.memory.MemoryStore.init(app)
                val url = intent.getStringExtra("url")?.trim().orEmpty()
                val nm2 = intent.getStringExtra("name") ?: "local-mcp"
                val auth = intent.getStringExtra("auth") ?: top.nephari.data.McpRepo.AUTH_NONE
                val tok = intent.getStringExtra("token") ?: ""
                if (url.isBlank()) "用法：--es url <MCP 地址>"
                else {
                    Thread {
                        val out = runCatching {
                            val existing = top.nephari.data.McpRepo.list().firstOrNull { it.url == url }
                            val id = existing?.id ?: top.nephari.data.McpRepo.create(
                                nm2, url, auth, "", "本机 MCP", true,
                                top.nephari.data.McpRepo.TP_AUTO, tok,
                            )
                            val srv = top.nephari.tools.McpTools.connect(id)
                            val tools = top.nephari.data.McpRepo.enabledTools().size
                            "mcpadd ⇒ id=$id · 连接=${if (srv != null) "ok" else "失败"} · 工具数=$tools"
                        }.getOrElse { "失败：${it.javaClass.simpleName} ${it.message}" }
                        Log.i(TAG, out)
                    }.start()
                    "mcpadd 已开跑"
                }
            }
            // ★★ 2026-10-17（MCP OAuth 验收）：建一条 OAuth 服务器并跑完整授权
            //   用法：--es op mcpoauth --es url http://host:8799/mcp [--es name mock]
            // ★★ 2026-10-17（MCP OAuth 验收）：直接调一次 MCP 工具（验 token 过期后的自动刷新）
            //   用法：--es op mcpcall --ei id 1 --es tool echo --es text hi
            "mcpcall" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.McpRepo.init(app)
                val sid = intent.getLongExtra("id", 1L)
                val tool = intent.getStringExtra("tool") ?: "echo"
                val text = intent.getStringExtra("text") ?: "hi"
                Thread {
                    val r = runCatching {
                        top.nephari.tools.McpTools.run(
                            "mcp__${sid}__$tool",
                            org.json.JSONObject().put("text", text).toString(),
                        )
                    }.getOrElse { "异常：${it.javaClass.simpleName} ${it.message}" }
                    Log.i(TAG, "MCPCALL ⇒ ${r.take(300)}")
                }.start()
                "mcpcall 已开跑"
            }
            "mcpoauth" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.McpRepo.init(app)
                val url = intent.getStringExtra("url")?.trim().orEmpty()
                val nm2 = intent.getStringExtra("name") ?: "mock-oauth"
                if (url.isBlank()) {
                    "用法：--es url <mcp 地址>"
                } else {
                    Thread {
                        val out = runCatching {
                            val existing = top.nephari.data.McpRepo.list().firstOrNull { it.url == url }
                            val id = existing?.id
                                ?: top.nephari.data.McpRepo.create(
                                    nm2, url, top.nephari.data.McpRepo.AUTH_OAUTH, "", "oauth 验收", true,
                                    top.nephari.data.McpRepo.TP_AUTO, "",
                                )
                            // ① 发现 + 注册 + 拼授权 URL（与 UI 里「去授权」同一条路）
                            val authUrl = top.nephari.net.McpOAuth.begin(app, id, url)
                            // ② 不弹浏览器，直接跟一遍拿 302 里的 code —— 只跳过"人点授权"这一步
                            var code = ""
                            var state = ""
                            okhttp3.OkHttpClient.Builder().followRedirects(false).build()
                                .newCall(okhttp3.Request.Builder().url(authUrl).get().build())
                                .execute().use { r ->
                                    val loc = r.header("Location").orEmpty()
                                    val q = android.net.Uri.parse(loc)
                                    code = q.getQueryParameter("code").orEmpty()
                                    state = q.getQueryParameter("state").orEmpty()
                                }
                            // ③ 回调里那条路：换 token 存进保险柜
                            val note = top.nephari.net.McpOAuth.complete(app, code, state)
                            // ④ 带 Bearer 真连一次，看工具清单
                            val probe = top.nephari.tools.McpTools.connect(id)
                            val tools = top.nephari.tools.McpTools.names().size
                            "serverId=$id · $note · 连接=${if (probe != null) "ok" else "失败"} · 工具数=$tools"
                        }.getOrElse { "失败：${it.javaClass.simpleName} ${it.message}" }
                        Log.i(TAG, "MCPOAUTH ⇒ $out")
                    }.start()
                    "mcpoauth 已开跑"
                }
            }
            // ★★ 2026-10-17：唤醒成功率自测（与设置页同一个对象）—— --es op bench [--ei secs 30] / benchstop
            "bench" -> {
                top.nephari.Prefs.init(app)
                val secs = intent.getIntExtra("secs", 30)
                top.nephari.speech.WakeWordBench.start(app, secs)
                "自测已开始 ${secs}s（结果看日志 NephosBench）"
            }
            "benchstop" -> {
                val st = top.nephari.speech.WakeWordBench.state.value
                top.nephari.speech.WakeWordBench.stop()
                Log.i(TAG, "NephosBench 停止：已听到 ${st.hits} 次 / ${st.totalSec} 秒")
                "自测已停止（此前 ${st.hits} 次）"
            }
            // ★★ 2026-10-17：浮窗预览（不动语音会话，只看 UI）——用法：--es op overlay [--es op overlayhide] 
            "overlay" -> {
                top.nephari.Prefs.init(app)
                val ok = top.nephari.a11y.WakeOverlay.isAvailable(app)
                if (ok) top.nephari.a11y.WakeOverlay.show(app)
                "浮窗预览：无障碍=${ok}（结果看日志 NephosIsland）"
            }
            "overlayhide" -> {
                top.nephari.a11y.WakeOverlay.hide()
                "浮窗已收起"
            }
            // ★★ 2026-10-17（B8 排错）：**录一段麦克风原始音频**（与 KWS 同一个采集配置），
            //   目的是把"真机听到的音频"拿回电脑离线跑模型 ⇒ 分清"声学丢了"还是"管线丢了"。
            //   用法：--es op kwsrec [--ei secs 6] [--es src voice|mic]
            "kwsrec" -> {
                val secs = intent.getIntExtra("secs", 6).coerceIn(1, 30)
                val micSrc = intent.getStringExtra("src")?.trim()?.lowercase() != "voice"
                Thread {
                    val sr = 16000
                    val minBuf = android.media.AudioRecord.getMinBufferSize(
                        sr, android.media.AudioFormat.CHANNEL_IN_MONO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT,
                    )
                    val src = if (micSrc) android.media.MediaRecorder.AudioSource.MIC
                    else android.media.MediaRecorder.AudioSource.VOICE_RECOGNITION
                    val rec = android.media.AudioRecord(
                        src, sr, android.media.AudioFormat.CHANNEL_IN_MONO,
                        android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, sr / 5 * 2),
                    )
                    val out = java.io.ByteArrayOutputStream()
                    rec.startRecording()
                    val buf = ShortArray(sr / 10)
                    val t0 = System.currentTimeMillis()
                    var peak = 0
                    while (System.currentTimeMillis() - t0 < secs * 1000L) {
                        val n = rec.read(buf, 0, buf.size)
                        if (n <= 0) continue
                        for (i in 0 until n) {
                            val v = buf[i].toInt()
                            if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v)
                            out.write(v and 0xff); out.write((v shr 8) and 0xff)
                        }
                    }
                    rec.stop(); rec.release()
                    val wav = top.nephari.speech.Wav.encodePcm16(out.toByteArray(), sr, 1)
                    java.io.File(app.filesDir, "kwsrec.wav").writeBytes(wav)
                    Log.i(
                        TAG,
                        "KWSCAP 完成：${secs}s · 源=${if (micSrc) "MIC" else "VOICE_RECOGNITION"} · " +
                            "字节=${wav.size} · 峰值=${peak}（满量程 32767）· 路径=filesDir/kwsrec.wav",
                    )
                }.start()
                "kwsrec 已开录 ${secs}s（结果看日志 KWSCAP）"
            }
            "vturn" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.CapabilityStore.init(app)
                top.nephari.engine.AgentEngine.init(app)
                val text = intent.getStringExtra("text")
                    ?: "图里那串字符是什么？只回那串字符，别的话都不要说。"
                val conv = intent.getLongExtra("conv", 0L)
                Thread {
                    val s = top.nephari.engine.AgentEngine.newSession(convId = conv)
                    s.send(text, listOf(top.nephari.engine.VisionProbe.knownImageB64())) { e ->
                        when (e) {
                            is top.nephari.engine.AgentEvent.AssistantDone ->
                                Log.i(TAG, "TEST_MEM vturn → 答复：${e.fullText.take(400)}")
                            is top.nephari.engine.AgentEvent.Failed ->
                                Log.i(TAG, "TEST_MEM vturn → 拦下/失败：${e.message}")
                            else -> {}
                        }
                    }
                    Log.i(TAG, "TEST_MEM vturn → 收尾")
                }.start()
                "vturn 已开跑（结果看日志 TEST_MEM vturn → …）"
            }
            // ★ G4：真搜一次（**要联网 ⇒ 起线程**）
            //   用法：--es op websearch --es q <查询词>
            //   ⚠️ 名字**不能叫 search**：下面已经有个记忆检索的 "search" 分支（同一 when 重复分支只是警告，会静静打错）
            "websearch" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.SearchStore.init(app)
                val q = intent.getStringExtra("q") ?: ""
                if (q.isBlank()) "用法：--es q <查询词>"
                else {
                    Thread {
                        val out = runCatching { top.nephari.tools.WebSearch.run(q) }
                            .getOrElse { "异常：" + it.message }
                        Log.i(TAG, "TEST_MEM search → " + out.take(700))
                    }.start()
                    "search 已开跑（q=$q）"
                }
            }
            // ★ G4：**只测一家**（= 设置页每行【测试】按钮的同一套逻辑，不走回落链）
            //   用法：--es op searchtest --es id bocha [--es q 今天天气]
            "searchtest" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.SearchStore.init(app)
                val sid = intent.getStringExtra("id") ?: ""
                val qq = intent.getStringExtra("q") ?: "今天天气"
                val pp = top.nephari.data.SearchStore.all().firstOrNull { it.id == sid }
                if (pp == null) "找不到槽位 $sid"
                else {
                    Thread {
                        val out = kotlinx.coroutines.runBlocking { top.nephari.tools.WebSearch.testOne(pp, qq) }
                        Log.i(TAG, "TEST_MEM searchtest[${pp.label}] → " + out.line())
                    }.start()
                    "单家测试已开跑（${pp.label}，q=$qq）"
                }
            }
            // ★ G3 验收：**假图走真链**（不依赖 UI 选图，直接用探针那张已知图 240×160 K7Q）
            //   用法：--es op visiontest [--el conv <id>] [--es text 这张图里有什么？]
            "visiontest" -> {
                top.nephari.Prefs.init(app)
                val vconv = intent.getLongExtra("conv", 1L)
                val vq = intent.getStringExtra("text") ?: "这张图里有什么？"
                Thread {
                    val b64 = top.nephari.engine.VisionProbe.knownImageB64()
                    val sess = top.nephari.engine.AgentEngine.newSession(convId = vconv)
                    val sb = StringBuilder()
                    sess.send(vq, listOf(b64)) { ev ->
                        when (ev) {
                            is top.nephari.engine.AgentEvent.AssistantDone -> sb.append("回复=").append(ev.fullText)
                            is top.nephari.engine.AgentEvent.Failed -> sb.append("失败=").append(ev.message)
                            else -> {}
                        }
                    }
                    Log.i(TAG, "TEST_MEM visiontest → " + sb.toString().take(800))
                }.start()
                "visiontest 已开跑（conv=$vconv）"
            }
            // ★ B3 ⑤（乙-32）：**多图 / 真文件**图轮钩子 —— 与 UI 同一条发送路径（`send(text, images)`）
            //   用法：--es op vsend --es files "a.jpg|b.jpg" --es text "依次说出每张图里的字符" [--el conv 0]
            //   私有目录可直接给文件名；也接受绝对路径。逐张 ImagePrep.report ＋ 真跑一轮 → 结果看日志
            //   （NephariVision 报岗位 / NephariUsage 报 token / TEST_MEM vsend 报答复）。
            "vsend" -> {
                top.nephari.Prefs.init(app)
                top.nephari.data.CapabilityStore.init(app)
                top.nephari.engine.AgentEngine.init(app)
                val files = (intent.getStringExtra("files") ?: "").split("|")
                    .map { it.trim() }.filter { it.isNotEmpty() }
                val text = intent.getStringExtra("text")
                    ?: "依次说出每张图里的那串字符，只回字符本身，用逗号隔开。"
                val conv = intent.getLongExtra("conv", 0L)
                if (files.isEmpty()) "用法：--es files \"a.jpg|b.jpg\""
                else {
                    Thread {
                        val imgs = files.mapNotNull { p ->
                            val full = if (java.io.File(p).isAbsolute) p
                                else java.io.File(app.filesDir, p).absolutePath
                            if (java.io.File(full).length() <= 0) {
                                Log.i(TAG, "TEST_MEM vsend ✗ 读不了：$full"); null
                            } else {
                                Log.i(TAG, "TEST_MEM vsend ← $full ｜ " +
                                    top.nephari.engine.ImagePrep.report(full))
                                top.nephari.engine.ImagePrep.prep(full)
                            }
                        }
                        Log.i(TAG, "TEST_MEM vsend → 共 ${imgs.size} 张，conv=$conv")
                        val s = top.nephari.engine.AgentEngine.newSession(convId = conv)
                        s.send(text, imgs) { e ->
                            when (e) {
                                is top.nephari.engine.AgentEvent.AssistantDone ->
                                    Log.i(TAG, "TEST_MEM vsend → 答复：${e.fullText.take(400)}")
                                is top.nephari.engine.AgentEvent.Failed ->
                                    Log.i(TAG, "TEST_MEM vsend → 失败：${e.message}")
                                else -> {}
                            }
                        }
                        Log.i(TAG, "TEST_MEM vsend → 收尾")
                    }.start()
                    "vsend 已开跑（${files.size} 张，conv=$conv）"
                }
            }
            "write" -> {
                // ★ B1/B2 验收用：--es main true ⇒ 直接进**稳定层**（主记忆），才能演“注入块变了”那一幕
                val isMain = intent.getStringExtra("main") == "true"
                val (a, i) = top.nephari.memory.MemoryStore.write(text, source = "test", main = isMain)
                "$a id=$i" + if (isMain) "（已进稳定层）" else ""
            }
            "search" -> {
                // ★ 必须后台：云端 embedder 会发网络请求，广播 onReceive 跑在主线程 ⇒
                //   在主线程发网络会抛 NetworkOnMainThreadException（退成关键词，看着像 bug）
                bg(app, op) { top.nephari.memory.MemoryStore.search(text, limit = top.nephari.Prefs.searchLimit)   // ★ 走设置项
                    .joinToString("\n") { "[${it.id}] ${it.content}" }.ifEmpty { "（无命中）" } }
                "检索已启后台（结果看 last-mem.json / logcat NephariMem）"
            }
            "update" -> if (top.nephari.memory.MemoryStore.update(id, text)) "updated id=$id" else "not-found id=$id"
            "delete" -> if (top.nephari.memory.MemoryStore.delete(id)) "deleted id=$id" else "not-found id=$id"
            "list" -> top.nephari.memory.MemoryStore.listTagged(200)
                .joinToString("\n").ifEmpty { "（空）" }
            else -> top.nephari.memory.MemoryStore.health()
        }
        val st = top.nephari.memory.MemoryStore.stats()
        val json = org.json.JSONObject().apply {
            put("op", op); put("result", result)
            put("count", st.count); put("mainCount", st.mainCount)
            put("mainTokens", st.mainTokens); put("totalTokens", st.totalTokens)
            put("mainBlockChars", top.nephari.memory.MemoryStore.mainBlock().length)
        }
        java.io.File(app.filesDir, "last-mem.json").writeText(json.toString())
        Log.i(TAG, "TEST_MEM $op → ${result.take(200)}")
    }

    /** 后台跑一个 op，结果写 last-mem.json + logcat（网络/模型加载不能占广播主线程） */
    private fun bg(app: Context, op: String, block: () -> String) {
        Thread {
            val r = try { block() } catch (t: Throwable) { "异常：" + (t.message ?: t.javaClass.simpleName) }
            runCatching {
                File(app.filesDir, "last-mem.json").writeText(
                    org.json.JSONObject().apply { put("op", op); put("result", r) }.toString())
            }
            Log.i(TAG, "TEST_MEM $op → $r")
        }.start()
    }

    /**
     * ★ 整库对拍钩子（评审 43 §四：不能只抽 20 条 —— 错是偶发的，抽不到）
     *   --es path /sdcard/tok-corpus.txt ⇒ 逐行编码，后台线程，结果写 files/last-tok.json
     */
    private fun runTokFile(app: Context, intent: Intent) {
        val path = intent.getStringExtra("path") ?: (app.filesDir.absolutePath + "/tok-corpus.txt")
        Thread {
            try {
                val lines = java.io.File(path).readLines()
                val arr = org.json.JSONArray()
                var n = 0
                for (line in lines) {
                    val t = line.trimEnd('\n', '\r')
                    if (t.isEmpty()) continue
                    val (ids, _) = top.nephari.memory.NephariWordPiece.encode(t)
                    arr.put(org.json.JSONObject().apply {
                        put("text", t)
                        put("ids", org.json.JSONArray(ids.toList()))
                    })
                    n++
                }
                java.io.File(app.filesDir, "last-tok.json").writeText(arr.toString())
                Log.i(TAG, "TEST_TOKFILE → $n 条已写 last-tok.json（源 $path）")
            } catch (t: Throwable) {
                Log.e(TAG, "TEST_TOKFILE 失败", t)
            }
        }.start()
    }

    /**
     * ★ 真机质量对照钩子（评审 42 §四 / 我的 B5-b；评审 46 §二 追加「排名分布」）：
     *   读 files/bench.json = {memories:[...], cases:[[id,"query",[relevant...]],...]}
     *   ⇒ 清空旧记忆 → 导入语料 → 逐条 search(limit=10) → 算 recall@10 / prec@10
     *   ⇒ ★ 另记：每个 relevant 条目实际排在第几位（1-based，未进 top-10 = -1）+ 汇总分布
     *   结果写 files/bench-result.json（★ 用“插入序号”对齐，不靠自增 id）
     *
     * ★ r80（P0）：全部 extras（都可选，不给就走旧默认）：
     *   `--ei k 8`        bench 用几条（★ 默认 8 = **线上真实参数**，别再拿 10 当默认）
     *   `--es legacy true`  复现旧算法（RRF k 写死 60 + 关键词不设资格线）—— 做单变量对照用
     *   `--es touch true`   复现旧评测（评测期间允许 touch 改库）—— ★ **默认就是冻结**，此开关只为复现脏基线
     *   `--es shuffle true` 打乱 case 顺序（固定种子）——「打乱后仍一致」才说明结果不依赖谁先跑
     *   `--es out 名字`     结果文件名（一次装机能跑多轮：正常序 / 打乱序 / 不同 k）
     *   ★ r81 排序消融开关（可叠，全默认 = 线上行为）：
     *     `--es nohits true` · `--es norecency true` · `--es nomain true`（撤掉三个非相关信号）
     *     `--es gate true|false`（关键词资格线）· `--ei rrfk 60`（显式指定 RRF k）· `--es autok true`（用自适应 k=max(10,n/2)）
     *   ★ r83：**不传这些开关时 = 产品默认**（= 旧算法那套：k=60 + 不设资格线）
     *   ★ 默认 `touchOnHit=false`：评测期间**不许改库**（这是 P0 的核心；不靠“记得加参数”）
     *
     * ★ 口径自证：先 EmbeddingSource.apply 把「当前配置」的 embedder 装上
     *   （readIt 不装的话 hasEmbedder=false 会退成纯关键词，却报「混合」—— 口径就假了）；
     *   结果里同时落下：来源 / 模型名 / dim / 生效 k / 生效 RRF k / 向量条数。
     */
    private fun runBench(app: Context, intent: Intent) {
        Thread {
            // ★ r84：**单飞锁** —— 广播若被投递两次，两轮会抢同一个库（实测出现过）⇒ 数据直接作废。
            if (!benchBusy.compareAndSet(false, true)) {
                Log.w(TAG, "BENCH 已在跑，忽略这次广播（防两轮同时抢一个库）")
                return@Thread
            }
            try {
                // ★ 口径第一步：按 App 当前配置装配 embedder（云端不通则自动回落内置）
                top.nephari.Prefs.init(app)
                // ★ P0（r80）：bench 钩子必须自己 init —— runMem 有、runBench 原来没有，
                //   以前“能跑”是因为 Activity 先跑过顺手 init 了；刚装完的进程里跑 ⇒ `MemoryStore 未 init`
                top.nephari.memory.MemoryStore.init(app)
                // ★ r272：`--es noembed true` ⇒ **模拟 embedder 不可用**（=「没装/没下好/推理报错」那条触发）
                //   ⇒ 检索走**纯关键词兜底路**（产品触发条件本身未改，这只是 bench 强制手段）。
                val noEmbed = intent.getStringExtra("noembed") == "true"
                val applied: String = if (noEmbed) {
                    top.nephari.memory.MemoryStore.setEmbedder(null)
                    Log.i(TAG, "BENCH 前置 embedding：noembed=true ⇒ 置空 embedder，走**纯关键词兜底路**")
                    "（noembed）关键词（无向量通道）"
                } else {
                    runCatching { top.nephari.memory.EmbeddingSource.apply(app) }
                        .getOrElse { "apply 失败：" + (it.message ?: it.javaClass.simpleName) }
                        .also { Log.i(TAG, "BENCH 前置 embedding：$it") }
                }

                val f = java.io.File(app.filesDir, "bench.json")
                val root = org.json.JSONObject(f.readText())
                val mems = root.getJSONArray("memories")
                val keep = intent.getStringExtra("keep") == "true"
                val idx: Map<Long, Int>
                if (keep) {
                    // ★ r86：测热库 —— 不重导，按 id 升序就把插入序号对上（touch 会改 updated_at，不能拿它当序）
                    idx = top.nephari.memory.MemoryStore.listAll(500).sortedBy { it.id }
                        .withIndex().associate { (i, m) -> m.id to i }
                    Log.i(TAG, "BENCH(keep) 用现有库：${idx.size} 条")
                } else {
                    top.nephari.memory.MemoryStore.clearAllForBench()
                    val inserted = ArrayList<Long>()
                    for (i in 0 until mems.length()) {
                        val (_, id) = top.nephari.memory.MemoryStore.write(mems.getString(i), main = false)
                        inserted.add(id)
                    }
                    idx = inserted.withIndex().associate { (i, id) -> id to i }
                }
                // 给向量补算留点时间（ensureVectors 是同步的，这里直接调）
                if (!noEmbed) top.nephari.memory.MemoryStore.ensureVectors(500)
                // ★ r84：**向量自检** —— 不齐就重试；仍不齐则在结果里挂警告（不给“看着正常”的脏数）
                var waited = 0
                while (!noEmbed && top.nephari.memory.MemoryStore.vectorCount() < mems.length() && waited < 20_000) {
                    top.nephari.memory.MemoryStore.ensureVectors(500)
                    Thread.sleep(500); waited += 500
                }
                val vecCount = top.nephari.memory.MemoryStore.vectorCount()
                Log.i(TAG, "BENCH 向量自检：$vecCount/${mems.length()}（等 ${waited}ms）")
                val hitsNow = top.nephari.memory.MemoryStore.listAll(500).map { it.hits }.sortedDescending()
                Log.i(TAG, "BENCH 库状态：hits=$hitsNow")
                val cases = root.getJSONArray("cases")
                // ★ P0（r80）：k 走**线上真实参数**（默认 8），不是 bench 里另设的一套
                val k = if (intent.hasExtra("k")) intent.getIntExtra("k", 8) else 8
                // ★ 消融/回放开关（都可叠）：legacy = 旧算法整体（k=60 + 关键词不设资格线）
                // ★ r83：**产品默认本身已经 = legacy 那一套**（r81 实测 P1/P2 更差）；
                //   不传 extras 时就把产品默认原样带下去 —— 直接取 RankOpts 的默认值，保证与线上一致。
                val legacy = intent.getStringExtra("legacy") == "true"
                val kwGate = if (intent.hasExtra("gate")) intent.getStringExtra("gate") == "true"
                             else if (legacy) false else top.nephari.memory.MemoryStore.RankOpts().kwGate
                // ★ r218：**绝对资格线**开关（默认开 = 产品口径）；`--es noabsgate true` ⇒ 同一次构建内复现 r217 前「填满 k 条」
                val absGate = intent.getStringExtra("noabsgate") != "true"
                // ★ r271：**相对边距**开关（默认开 = 产品口径）；`--es norel true` ⇒ 只留 r218 的绝对线（同构建单变量对照）
                val relGate = intent.getStringExtra("norel") != "true"
                val rrfkIn = if (intent.hasExtra("rrfk")) intent.getIntExtra("rrfk", 0) else 0
                val autok = intent.getStringExtra("autok") == "true"
                val rrfk: Double? = when {
                    rrfkIn > 0 -> rrfkIn.toDouble()                       // 显式指定
                    autok -> null                                          // 自适应 k = max(10, n/2)（r80 的 P1）
                    legacy -> top.nephari.memory.MemoryStore.RRF_K
                    else -> top.nephari.memory.MemoryStore.RankOpts().rrfKOverride  // ★ 产品默认
                }
                // ★ r81：撤掉一个信号就是“关一个开关”，不再靠 legacy 一刀切
                val opts = top.nephari.memory.MemoryStore.RankOpts(
                    kwGate = kwGate,
                    hitsBonus = intent.getStringExtra("nohits") != "true",
                    recencyBonus = intent.getStringExtra("norecency") != "true",
                    mainBonus = intent.getStringExtra("nomain") != "true",
                    rrfKOverride = rrfk,
                    absGate = absGate,
                    relGate = relGate,
                    kwFallbackLegacy = intent.getStringExtra("legacykw") == "true")
                // ★ 复现旧评测（允许 touch 改库）—— 用来验证“脏基线”能被复现出来
                val touch = intent.getStringExtra("touch") == "true"
                // ★ 「打乱后仍一致」：固定种子，可复现
                val shuffle = intent.getStringExtra("shuffle") == "true"
                val order = (0 until cases.length()).toMutableList()
                if (shuffle) java.util.Collections.shuffle(order, java.util.Random(20260924L))
                val outName = intent.getStringExtra("out") ?: "bench-result.json"
                Log.i(TAG, "BENCH 开跑：k=$k legacy=$legacy touch=$touch shuffle=$shuffle keep=$keep absGate=$absGate relGate=$relGate noembed=$noEmbed kwFallbackLegacy=${opts.kwFallbackLegacy} out=$outName")

                val out = org.json.JSONArray()
                var recSum = 0.0; var precSum = 0.0
                var at1 = 0; var at3 = 0; var at5 = 0; var mrrSum = 0.0
                // ★ 排名分布桶（对「每一条 relevant」计数，而不是对 case 计数）；桶上限跟 k 走
                val hi = maxOf(6, k)
                val dist = linkedMapOf("1" to 0, "2-3" to 0, "4-5" to 0, "6-$hi" to 0, ">$hi" to 0)
                var relTotal = 0
                var foundSum = 0.0; var foundN = 0
                for (i in order) {
                    val c = cases.getJSONArray(i)
                    val q = c.getString(1)
                    val rel = (0 until c.getJSONArray(2).length()).map { c.getJSONArray(2).getInt(it) }
                    val hits = top.nephari.memory.MemoryStore.search(q, limit = k, touchOnHit = touch, opts = opts)
                    val pos = hits.mapNotNull { idx[it.id] }
                    val hitN = pos.count { it in rel }
                    val rec = if (rel.isEmpty()) 0.0 else hitN.toDouble() / rel.size
                    val prec = hitN.toDouble() / maxOf(1, pos.size)
                    recSum += rec; precSum += prec
                    // ★ 每个 relevant 的排名：1-based；不在 top-k = -1
                    val ranks = rel.map { r -> pos.indexOf(r).let { p -> if (p >= 0) p + 1 else -1 } }
                    ranks.forEach { rk ->
                        relTotal++
                        val bucket = when {
                            rk == 1 -> "1"
                            rk in 2..3 -> "2-3"
                            rk in 4..5 -> "4-5"
                            rk in 6..hi -> "6-$hi"
                            else -> ">$hi"
                        }
                        dist[bucket] = (dist[bucket] ?: 0) + 1
                        if (rk > 0) {
                            foundSum += rk; foundN++
                            if (rk == 1) at1++
                            if (rk <= 3) at3++
                            if (rk <= 5) at5++
                            mrrSum += 1.0 / rk
                        }
                    }
                    out.put(org.json.JSONObject().put("q", q).put("returned", org.json.JSONArray(pos))
                        .put("rel", org.json.JSONArray(rel)).put("recall", rec).put("prec", prec)
                        .put("ranks", org.json.JSONArray(ranks)))
                }
                val n = maxOf(1, cases.length())
                val relN = maxOf(1, relTotal)
                val emb = top.nephari.memory.MemoryStore.currentEmbedder()
                val res = org.json.JSONObject().apply {
                    put("n", cases.length())
                    put("k", k)
                    put("legacy", legacy)
                    put("rankOpts", org.json.JSONObject().apply {
                        put("kwGate", opts.kwGate); put("hitsBonus", opts.hitsBonus)
                        put("recencyBonus", opts.recencyBonus); put("mainBonus", opts.mainBonus)
                        put("rrfKOverride", opts.rrfKOverride ?: -1.0)
                        put("absGate", opts.absGate)
                        put("relGate", opts.relGate)
                        put("kwFallbackLegacy", opts.kwFallbackLegacy)
                    })
                    put("touchOnHit", touch)
                    put("keep", keep)
                    put("hitsDesc", org.json.JSONArray(hitsNow))
                    put("shuffle", shuffle)
                    put("caseOrder", org.json.JSONArray(order))
                    put("recall@k", recSum / n)
                    put("prec@k", precSum / n)
                    // ★ 更贴目的的三个数（R5：@10 在小语料上是天花板，没区分度）
                    put("at1", at1.toDouble() / relN)
                    put("at3", at3.toDouble() / relN)
                    put("at5", at5.toDouble() / relN)
                    put("mrr", mrrSum / relN)
                    put("mode", if (top.nephari.memory.MemoryStore.hasEmbedder()) "混合" else "关键词")
                    put("vectorCount", top.nephari.memory.MemoryStore.vectorCount())
                    put("staleVectorCount", top.nephari.memory.MemoryStore.staleVectorCount())
                    // ★ 口径自证（来源 / 模型 / dim / 生效 k / 生效 rrfK）
                    put("embedSource", top.nephari.memory.MemoryStore.sourceLabel())
                    put("embedModel", emb?.modelId ?: "-")
                    put("embedDim", emb?.dim ?: 0)
                    put("embedReady", top.nephari.memory.MemoryStore.hasEmbedder())
                    // ★ r84：自检结论随结果一起落 —— 向量不齐的轮次一眼能认出来
                    put("vectorSelfCheck", if (vecCount >= cases.length()) "OK($vecCount/${cases.length()})"
                        else "⚠️向量不全 $vecCount/${cases.length()}")
                    put("rrfKConst", top.nephari.memory.MemoryStore.RRF_K)
                    put("rrfKEffective", top.nephari.memory.MemoryStore.lastRrfK)
                    put("embedDescribe", applied + " ｜ " + top.nephari.memory.EmbeddingSource.describe(app))
                    // ★ 排名分布（relevantTotal = 所有 case 的 relevant 条目总数）
                    put("relevantTotal", relTotal)
                    put("rankDist", org.json.JSONObject().also { o -> dist.forEach { (bk, bv) -> o.put(bk, bv) } })
                    put("rankFoundAvg", if (foundN > 0) foundSum / foundN else 0.0)
                    put("rankFoundN", foundN)
                    put("detail", out)
                }
                java.io.File(app.filesDir, outName).writeText(res.toString())
                Log.i(TAG, "BENCH → 模式=%s k=%d legacy=%s touch=%s 打乱=%s @1=%.1f%% @3=%.1f%% @5=%.1f%% MRR=%.3f 命中位=%.2f 分布=%s（rrfK %.0f→%.0f 来源=%s 模型=%s dim=%d n=%d out=%s）".format(
                    res.getString("mode"), k, legacy, touch, shuffle,
                    (at1.toDouble() / relN) * 100, (at3.toDouble() / relN) * 100, (at5.toDouble() / relN) * 100,
                    mrrSum / relN, res.getDouble("rankFoundAvg"), dist.toString(),
                    top.nephari.memory.MemoryStore.RRF_K, top.nephari.memory.MemoryStore.lastRrfK,
                    res.getString("embedSource"), res.getString("embedModel"), res.getInt("embedDim"),
                    cases.length(), outName))
            } catch (t: Throwable) {
                Log.e(TAG, "BENCH 失败", t)
            } finally {
                benchBusy.set(false)
            }
        }.start()
    }

    /**
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_TOK
     *   ⇒ 读 assets/tok-test.txt 逐行编码，结果写 files/last-tok.json
     */
    private fun runTok(app: Context, intent: Intent) {
        val arr = org.json.JSONArray()
        val lines = app.assets.open("tok-test.txt").bufferedReader().use { it.readLines() }
        for (line in lines) {
            if (line.isBlank()) continue
            val (ids, _) = top.nephari.memory.NephariWordPiece.encode(line)
            arr.put(org.json.JSONObject().apply {
                put("text", line)
                put("ids", org.json.JSONArray(ids.toList()))
            })
        }
        java.io.File(app.filesDir, "last-tok.json").writeText(arr.toString())
        Log.i(TAG, "TEST_TOK → ${arr.length()} 条已写 last-tok.json")
    }

    /**
     * ★★ r182：本地工具（`local` 域）自检钩子（形态定稿：只有域总闸）
     *
     *   # 列出**模型真正看到的那份清单**（含 local_*，按域总闸过滤后）
     *   ... -a top.nephari.TEST_LOCAL --es do list
     *   # 域总闸（持久化）—— on / off / reset（reset = 回默认=开）
     *   ... --es do off          （域总闸关 ⇒ 这批工具都不注册、调用如实拒）
     *   ... --es do on           （域总闸开）
     *   ... --es do reset        （回默认）
     *   # 走【与模型同一条派发】调一个工具（可验“关了就拒”）
     *   ... --es do call --es name local_time --es args "{}"
     *   # 时钟（r182）：设闹钟 / 设计时器 / 秒表 / 打开时钟页
     *   ... --es do call --es name local_clock --es args '{"kind":"alarm","hour":9,"minute":30,"label":"验收"}'
     *   ... --es do call --es name local_clock --es args '{"kind":"timer","length":60,"label":"验收"}'
     *   ... --es do call --es name local_clock --es args '{"kind":"stopwatch","action":"start"}'
     *   # ★★ r185：应用信息（local_apps）—— 列表 / 屏幕使用时间 / 当前前台
     *   ... --es do call --es name local_apps --es args '{"kind":"list"}'
     *   ... --es do call --es name local_apps --es args '{"kind":"usage","arg":"today"}'
     *   ... --es do call --es name local_apps --es args '{"kind":"foreground"}'
     *   # 等价于“模型调了 local_ask”（弹问答卡；★ 聊天页要开着，否则 **如实拒 / 超时**）
     *   ... --es do call --es name local_ask --es args '{"questions":[{"id":"q1","question":"今晚吃什么？","options":["面","饭"],"selection_type":"single"}]}'
     *   # 建一条会话（验收用；返 conv id，再用 --es go chat --el conv <id> 开会话页）
     *   ... -a top.nephari.TEST_LOCAL --es do newconv
     *
     * 结果 → <filesDir>/last-local.json（另外 log tag=NephosTest）
     * ★ 不绕闸：`call` 走的就是 `ToolRegistry.runTool`（与引擎同一条）。
     */
    /**
     * ★★ 2026-11-27（su-inside-poc）：`align` 现在一律 ok("no-helper") —— su 后端没有常驻进程要对齐。
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ALIGN
     *   结果：files/last-align.json（保留入口，调用方不崩）
     */
    private fun runAlign(app: Context, intent: Intent) {
        Thread {
            val t0 = System.currentTimeMillis()
            top.nephari.priv.PrivilegeManager.init(app)
            val r = top.nephari.priv.PrivilegeManager.call("align", "")
            val text = org.json.JSONObject().apply {
                put("running", false)
                put("ok", r.ok)
                put("ms", System.currentTimeMillis() - t0)
                put("busybox", top.nephari.priv.su.SuBackend.busybox() ?: "none")
                put("rootfs", top.nephari.priv.su.SuBackend.rootfsDir())
                put("detail", r.data ?: r.error ?: "")
            }.toString()
            Log.i(TAG, "ALIGN ⇒ " + text.replace("\n", " "))
            runCatching { File(app.filesDir, "last-align.json").writeText(text + "\n") }
        }.start()
    }

    private fun askLiveJson(): org.json.JSONArray {
        val a = org.json.JSONArray()
        top.nephari.tools.AskBus.liveAsks().forEach { k ->
            a.put(org.json.JSONObject().apply {
                put("callId", k.callId); put("conv", k.convId)
                put("kind", if (k.kind == top.nephari.tools.AskBus.Kind.QUESTION) "question" else "permission")
                put("questions", org.json.JSONArray(k.questions.map { it.question }))
                put("action", k.action); put("target", k.target); put("hash", k.hash)
            })
        }
        return a
    }

    private fun runLocal(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            top.nephari.tools.LocalTools.init(app)
            top.nephari.tools.ExecTool.init(app)
            top.nephari.engine.AgentEngine.init(app)
            top.nephari.exec.TierRouter.init(app)
            top.nephari.tools.HostShell.init(app)
            val out = org.json.JSONObject()
            val doWhat = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty()
            out.put("do", doWhat)
            try {
                val caps = Executors.caps(app)
                when (doWhat) {
                    "on", "off", "reset" -> {
                        // ★★ r182：形态定稿 —— 只有**域总闸**一个开关（r179 那 6 个单独开关已拆）
                        when (doWhat) {
                            "off" -> top.nephari.Prefs.localDomainOn = false
                            else -> top.nephari.Prefs.localDomainOn = true   // on / reset（reset = 回默认=开）
                        }
                        out.put("set", "domain=" + (if (top.nephari.Prefs.localDomainOn) "on" else "off"))
                    }
                    "gate" -> {
                        // ★★ r256：权限声明页「App 侧开关」—— dump / 设置（落盘）
                        //   --es do gate                                        ⇒ dump
                        //   --es do gate --es feature media --es on false       ⇒ 关
                        val feature = intent.getStringExtra("feature").orEmpty().trim()
                        if (feature.isNotEmpty()) {
                            val on = intent.getBooleanExtra("on", true)
                            top.nephari.tools.PermGate.set(feature, on)
                            out.put("set", feature + "=" + (if (top.nephari.tools.PermGate.on(feature)) "on" else "off"))
                        }
                        out.put("gates", top.nephari.Prefs.permFeaturesLine())
                    }
                    "newconv" -> {
                        // ★ r181：验收用 —— 建一条会话并返 id
                        top.nephari.data.ConversationRepo.init(app)
                        out.put("conv", top.nephari.data.ConversationRepo.newConversation("ask-验收"))
                    }
                    "call" -> {
                        val name = intent.getStringExtra("name").orEmpty().trim()
                        val args = intent.getStringExtra("args") ?: "{}"
                        out.put("name", name); out.put("args", args)
                        out.put("result", top.nephari.tools.ToolRegistry.runTool(name, args, caps, 0L))
                    }
                    // ★★ r193（乙-2）：验收用 —— 在**指定会话**里模拟一次工具调用（走引擎同一条 execTool）
                    //   没有模型的机器靠它造出「内联卡」现场（卡会发到该条会话的聊天页）
                    //   ... --es do tool --es conv <id> --es name local_ask --es args '<questions JSON>'
                    "tool" -> {
                        val conv = intent.getStringExtra("conv")?.trim()?.toLongOrNull() ?: 0L
                        val name = intent.getStringExtra("name").orEmpty().trim()
                        val args = intent.getStringExtra("args") ?: "{}"
                        val callId = intent.getStringExtra("callid")?.trim().orEmpty()
                            .ifBlank { "ask-" + System.currentTimeMillis() }
                        val s = top.nephari.engine.AgentEngine.sessionForConv(conv)
                        out.put("conv", conv); out.put("callId", callId); out.put("name", name)
                        out.put("result", s.simulateToolCall(callId, name, args) { ev ->
                            android.util.Log.i(TAG, "ASK-EVT ${ev.javaClass.simpleName} $ev")
                        })
                        out.put("live", askLiveJson())
                    }
                    // ★★ r193（乙-2）：此刻还有哪几张卡挂着
                    "asklive" -> out.put("live", askLiveJson())
                    // ★★ r193（乙-2）：无头「答 / 跳过」（与 UI 点卡走同一条 resolveAsk）
                    //   ... --es do resolve --es conv <id> --es callid <id> --es choice allow|skip|<答案JSON>
                    "resolve" -> {
                        val conv = intent.getStringExtra("conv")?.trim()?.toLongOrNull() ?: 0L
                        val callId = intent.getStringExtra("callid").orEmpty().trim()
                        val choice = intent.getStringExtra("choice").orEmpty()
                        val s = top.nephari.engine.AgentEngine.sessionForConv(conv)
                        out.put("callId", callId); out.put("choice", choice)
                        out.put("filled", s.resolveAsk(callId, choice) { ev ->
                            android.util.Log.i(TAG, "ASK-EVT ${ev.javaClass.simpleName} $ev")
                        })
                        out.put("live", askLiveJson())
                        out.put("messages", s.dumpMessages())
                    }
                    // ★★ r193（乙-2）：看某会话「下一轮要发出去的内容」里的那条 tool 输出（回填证据）
                    "dumpmsg" -> {
                        val conv = intent.getStringExtra("conv")?.trim()?.toLongOrNull() ?: 0L
                        out.put("messages", top.nephari.engine.AgentEngine.sessionForConv(conv).dumpMessages())
                    }
                    // ★★ r193（乙-2）：许可记忆现场（允许 ⇒ Perms.remember / 跳过 ⇒ ASK_SKIPPED）
                    "mem" -> out.put("memory", top.nephari.exec.Perms.memoryJson())
                    "status" -> { /* 只报现状 */ }
                    // ★★ r186：权限声明页数据的自检口（与 manifest 声明逐条对照）
                    "perm" -> {
                        out.put("permCount", top.nephari.tools.AppPermissions.enumerate(app).size)
                        out.put("perm", top.nephari.tools.AppPermissions.toJson(app))
                        out.put("permLines", top.nephari.tools.AppPermissions.lines(app))
                    }
                    // ★★ r186：沙盒网络开关（持久化）—— neton / netoff；也可 --es on true|false
                    "neton", "netoff", "net" -> {
                        val on = when (doWhat) {
                            "neton" -> true
                            "netoff" -> false
                            else -> intent.getBooleanExtra("on", true)
                        }
                        top.nephari.Prefs.sandboxNetOn = on
                        out.put("set", "sandboxNet=" + (if (on) "on" else "off"))
                    }
                    // ★★ r288：三个**默认关**工具的开关（验收用）—— wifi / bt / loc
                    //   ... --es do wifi --ez on true|false / --es do bt ... / --es do loc ...
                    "wifi", "bt", "loc" -> {
                        val on = intent.getBooleanExtra("on", true)
                        when (doWhat) {
                            "wifi" -> top.nephari.Prefs.wifiToolOn = on
                            "bt" -> top.nephari.Prefs.bluetoothToolOn = on
                            else -> top.nephari.Prefs.locationToolOn = on
                        }
                        out.put("set", doWhat + "=" + (if (on) "on" else "off"))
                    }
                    else -> {
                        // list（默认）：把**真实清单**列出来（关掉的不在里头）
                        val arr = top.nephari.tools.ToolRegistry.declarations(caps)
                        val names = (0 until arr.length()).map {
                            arr.getJSONObject(it).getJSONObject("function").getString("name")
                        }
                        out.put("count", names.size)
                        out.put("names", org.json.JSONArray(names))
                        out.put("localNames", org.json.JSONArray(names.filter { it.startsWith("local_") }))
                    }
                }
                out.put("line", top.nephari.Prefs.localToolsLine())
                out.put(
                    "switches",
                    "domain=" + (if (top.nephari.Prefs.localDomainOn) "on" else "off") +
                        "｜wifi=" + (if (top.nephari.Prefs.wifiToolOn) "on" else "off") +
                        "｜bt=" + (if (top.nephari.Prefs.bluetoothToolOn) "on" else "off") +
                        "｜loc=" + (if (top.nephari.Prefs.locationToolOn) "on" else "off"),
                )
                out.put("net", top.nephari.Prefs.sandboxNetLine())
                out.put("cap", top.nephari.tools.LocalTools.capabilityLines())
                out.put(
                    "clock", org.json.JSONObject()
                        .put("running", top.nephari.Prefs.swRunning)
                        .put("accumMs", top.nephari.Prefs.swAccumMs)
                        .put("startElapsed", top.nephari.Prefs.swStartElapsed)
                        .put("elapsedRealtimeNow", android.os.SystemClock.elapsedRealtime()),
                )
                out.put("caps", caps.summary())
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "LOCAL ⇒ $text")
            runCatching { File(app.filesDir, "last-local.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r188 · `local_js`（内置 QuickJS native）自检钩子
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_JS
     *
     * 覆盖：① 1+2 ② 循环 1e6 ③ JSON 变换 ④ console.log 捕获 ⑤ 死循环超时 ⑥ 大分配内存上限 ⑦ 中文/emoji
     * 另量：引擎初始化耗时 / 冷启动首调耗时。结果 → <filesDir>/last-js.json（另打 log tag=NephosTest）
     * ★ 直调 `JsEngine`（量引擎本身）；工具面那个 `local_js` 走 TEST_LOCAL --es do call 验。
     */
    private fun runJs(app: Context, intent: Intent) {
        Thread {
            val out = org.json.JSONObject()
            try {
                // 引擎初始化（native 库加载 + create + 设限）
                out.put("engineInitMs", top.nephari.tools.JsEngine.engineInitOnce())
                // 冷启动首调（含 native 库首次落地）
                val tCold = System.currentTimeMillis()
                val cold = kotlinx.coroutines.runBlocking { top.nephari.tools.JsEngine.eval("1 + 2") }
                out.put("coldFirstMs", System.currentTimeMillis() - tCold)
                out.put("coldResult", cold.result ?: org.json.JSONObject.NULL)

                val cases = org.json.JSONArray()
                fun runCase(id: String, name: String, script: String, timeoutMs: Long = 10_000L) {
                    val o = kotlinx.coroutines.runBlocking {
                        top.nephari.tools.JsEngine.eval(script, timeoutMs)
                    }
                    cases.put(org.json.JSONObject().apply {
                        put("id", id); put("name", name); put("script", script)
                        put("ok", o.ok); put("ms", o.ms); put("kind", o.kind)
                        put("result", o.result ?: org.json.JSONObject.NULL)
                        put("logs", o.logs ?: org.json.JSONObject.NULL)
                        put("error", o.error ?: org.json.JSONObject.NULL)
                    })
                }
                runCase("1", "1+2", "1 + 2")
                runCase("2", "循环 1e6 求和", "(() => { let s = 0; for (let i = 0; i < 1000000; i++) s += i; return s; })()")
                runCase("3", "JSON 变换", "(() => { const o = { a: 1, b: [2, 3], c: { d: 'x' } }; return { sum: o.a + o.b[0] + o.b[1], c: o.c.d }; })()")
                runCase("4", "console.log 捕获", "console.log('hello', 42, {k: 'v'}); console.warn('warn-中文'); 'done'")
                runCase("5", "死循环超时", "while (true) {}", 10_000L)
                runCase("6", "大分配内存上限", "(() => { const b = new ArrayBuffer(128 * 1024 * 1024); return b.byteLength; })()")
                runCase("7", "中文/emoji 往返", "(() => { const s = '你好，作者 ☁️ 小狗🐕'; return s + ' | len=' + s.length; })()")
                out.put("cases", cases)
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "JS ⇒ $text")
            runCatching { File(app.filesDir, "last-js.json").writeText(text + "\n") }
        }.start()
    }

    private fun parseEnv(spec: String?): Map<String, String> {
        if (spec.isNullOrBlank()) return emptyMap()
        return spec.split(',', ';')
            .mapNotNull { seg ->
                val i = seg.indexOf('=')
                if (i <= 0) null else seg.substring(0, i).trim() to seg.substring(i + 1).trim()
            }
            .toMap()
    }

    /** 当前 SELinux 域（读 /proc/self/attr/current）—— 判「域保真」用 */
    private fun selinuxDomain(): String = runCatching {
        File("/proc/self/attr/current").readText().trim()
    }.getOrDefault("-")

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

    /**
     * ★★ 乙-1（2026-09-27）：**许可模型 ＋ 判口**自检钩子（UI 还没做 ⇒ 钩子驱动）
     *
     *   # 查状态（三层有效态 ＋ 记忆条数 ＋ 模拟）
     *   am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PERM --es do status
     *   # 设某个能力位三态（覆盖全局）：
     *   ... -a top.nephari.TEST_PERM --es do set --es slot delete_file --es state deny|ask|auto
     *   # 清单个位（回到回退链）/ 清全局 / 恢复出厂
     *   ... --es do clear --es slot delete_file      ／ --es do clear --es slot all
     *   # 全局默认：
     *   ... --es do global --es state ask
     *   # ★ 每次问：钩子模拟「允许 / 跳过」（只对下一次 ASK 生效）
     *   ... --es do allow    ／ ... --es do skip     ／ ... --es do simclear
     *   # 记忆表：列出 / 逐条收回 / 按位收回 / 清空
     *   ... --es do memlist ／ --es do revoke --es hash <hash> ／ --es do revoke --es slot delete_file ／ --es do memclear
     *   # ★ 触发一次调用看判定（走【唯一判口】TierRouter，by=hook）：
     *   ... --es do call --es action host.fs.delete --es payload host:/sdcard/a.txt
     *   # ★ 乙-3：写 adb 档「备用」脚本（与 UI 同一写入器）
     *   ... --es do boot
     *
     * 结果 → <filesDir>/last-perm.json（另外 log tag=NephosTest）
     * ★ 不绕判口：call 走的就是 `TierRouter.run`（与模型/UI 同一条）。
     */
    private fun runPerm(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            top.nephari.priv.PrivilegeManager.init(app)
            top.nephari.exec.TierRouter.init(app)
            top.nephari.tools.HostShell.init(app)
            runCatching { Thread.sleep(400) }
            val out = org.json.JSONObject()
            val doWhat = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", doWhat)
            try {
                fun slotArg(): top.nephari.exec.PermSlot? =
                    top.nephari.exec.PermSlot.entries.firstOrNull { it.id == intent.getStringExtra("slot")?.trim() }
                when (doWhat) {
                    "status" -> {
                        out.put("line", top.nephari.Prefs.permLine())
                        out.put("global", top.nephari.exec.Perms.globalState().label)
                        out.put("globalTouched", top.nephari.exec.Perms.globalTouched())
                        out.put("slots", top.nephari.exec.Perms.slotsJson())
                        out.put("memCount", top.nephari.exec.Perms.memory().size)
                        out.put("memory", top.nephari.exec.Perms.memoryJson())
                        out.put("sim", top.nephari.exec.Perms.simValue()?.let { if (it) "allow" else "skip" } ?: org.json.JSONObject.NULL)
                    }
                    "set" -> {
                        val s = slotArg()
                        val st = top.nephari.exec.PermState.byHuman(intent.getStringExtra("state"))
                        if (s == null) out.put("error", "未知 slot：${intent.getStringExtra("slot")}（可用：" +
                            top.nephari.exec.PermSlot.entries.joinToString("/") { it.id } + "）")
                        else if (st == null) out.put("error", "state 要 auto|ask|deny（或 自动/每次问/禁止）")
                        else {
                            top.nephari.exec.Perms.setSlot(s, st)
                            out.put("slot", s.id); out.put("state", st.label)
                            out.put("effective", top.nephari.exec.Perms.effective(s).label)
                        }
                    }
                    "clear" -> {
                        val which = intent.getStringExtra("slot")?.trim().orEmpty()
                        if (which == "all" || which.isBlank()) {
                            top.nephari.exec.PermSlot.entries.forEach { top.nephari.exec.Perms.clearSlot(it) }
                            out.put("cleared", "all")
                        } else {
                            val s = slotArg()
                            if (s == null) out.put("error", "未知 slot：$which")
                            else { top.nephari.exec.Perms.clearSlot(s); out.put("cleared", s.id) }
                        }
                    }
                    "global" -> {
                        val st = top.nephari.exec.PermState.byHuman(intent.getStringExtra("state"))
                        if (st == null) out.put("error", "state 要 auto|ask|deny")
                        else { top.nephari.exec.Perms.setGlobal(st); out.put("global", st.label) }
                    }
                    "allow" -> { top.nephari.exec.Perms.simAllow(); out.put("sim", "allow") }
                    "skip" -> { top.nephari.exec.Perms.simSkip(); out.put("sim", "skip") }
                    "simclear" -> { top.nephari.exec.Perms.simClear(); out.put("sim", "cleared") }
                    "memlist" -> out.put("memory", top.nephari.exec.Perms.memoryJson())
                    "revoke" -> {
                        val h = intent.getStringExtra("hash")?.trim().orEmpty()
                        val s = slotArg()
                        when {
                            h.isNotBlank() -> out.put("revoked", top.nephari.exec.Perms.revoke(h))
                            s != null -> out.put("revoked", top.nephari.exec.Perms.revokeSlot(s))
                            else -> out.put("error", "要给 --es hash <hash> 或 --es slot <id>")
                        }
                        out.put("memory", top.nephari.exec.Perms.memoryJson())
                    }
                    "memclear" -> { top.nephari.exec.Perms.clearMemory(); out.put("memCount", 0) }
                    // ★★ 乙-4：host.exec 对账（跑完可查：时刻 / 命令 / 退出码 / 耗时 / 谁批的）
                    "execaudit", "audit" -> {
                        out.put("execAudit", top.nephari.exec.TierRouter.execAuditText(20))
                        out.put("execAuditCount", top.nephari.exec.TierRouter.execAudits(1000).size)
                    }
                    "auditclear" -> { top.nephari.exec.TierRouter.clearExecAudit(); out.put("execAudit", "已清空") }
                    // ★★ 乙-3：adb 档「备用短命令」脚本（与 UI 同一个写入器，✗ 非旁路）
                    "boot" -> {
                        out.put("boot", top.nephari.ui.AdbBootScript.write(app))
                        out.put("path", top.nephari.ui.AdbBootScript.file(app)?.absolutePath ?: "(null)")
                        out.put("cmd", top.nephari.ui.AdbBootScript.TCPIP_CMD)
                        out.put("launch", top.nephari.ui.AdbBootScript.launchCommand())
                        out.put("short", top.nephari.ui.AdbBootScript.SHORT_CMD)
                    }
                    "reset" -> { top.nephari.exec.Perms.resetAll(); out.put("reset", true) }
                    "call" -> {
                        val action = intent.getStringExtra("action") ?: "host.settings.get"
                        val payload = intent.getStringExtra("payload") ?: ""
                        val kind = when ((intent.getStringExtra("kind") ?: "auto").lowercase()) {
                            "mgmt" -> top.nephari.exec.ActionKind.MGMT
                            "ops" -> top.nephari.exec.ActionKind.OPS
                            else -> top.nephari.exec.CapsTable.kindOf(action)
                        }
                        val by = intent.getStringExtra("by") ?: "hook"
                        // ★ 先拿**判定原文**（consume=false ⇒ 只看判口怎么判，不用掉模拟答案）
                        val v = top.nephari.exec.Perms.gate(action, payload, by, consume = false)
                        out.put("action", action); out.put("payload", payload); out.put("kind", kind.label)
                        out.put("verdict", v.kind.cn)
                        out.put("allow", v.allow)
                        out.put("verdictText", v.detail)
                        out.put("slot", v.slot?.id ?: org.json.JSONObject.NULL)
                        out.put("target", v.target)
                        out.put("hash", v.hash ?: org.json.JSONObject.NULL)
                        // ★ 再无论如何都**真跑一次**（走【唯一判口】run）⇒ 允许则执行、拒绝则如实拒并**留痕**（有痕⑦）
                        val o = top.nephari.exec.TierRouter.run(app, action, payload, kind, by)
                        out.put("ok", o.ok)
                        out.put("tier", o.tier?.id ?: "none")
                        out.put("detail", o.detail)
                        out.put("trace", o.trace)
                        // ★ run 已消费模拟并把记忆写进去（如「每次问·允许」）⇒ 回报事后记忆条数
                        out.put("memCount", top.nephari.exec.Perms.memory().size)
                        out.put("memCount", top.nephari.exec.Perms.memory().size)
                    }
                    else -> out.put("error", "不认识的 do：$doWhat（可用：status/set/clear/global/allow/skip/simclear/memlist/revoke/memclear/reset/call/boot）")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            out.put("line", top.nephari.Prefs.permLine())
            val text = out.toString()
            Log.i(TAG, "PERM ⇒ $text")
            runCatching { File(app.filesDir, "last-perm.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ 乙-25（r216）：界面小步自检钩子 —— **只在库里种一条「演示会话」**，让聊天页按**真路**渲染
     *   （工具药丸 / 记忆卡 / 表格卡 / 许可卡 —— 全部走 ChatScreen 的「历史回读」那条路 ✓）
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_UIPOLISH --es do seed
     *   adb shell am broadcast ... --es do ask --el conv <id>     # 在指定会话里发一张**活的**内联问答卡（验「审批类仍显眼」）
     *   adb shell am broadcast ... --es do cleanup                # 删掉所有「UI验收·药丸」演示会话（测试数据清干净）
     *
     * 结果 → <filesDir>/last-uipolish.json
     * ★ 只写演示会话（标题固定 DEMO_TITLE），✗ 不碰用户其它会话；✗ 不动引擎/工具/许可/沙盒/备份
     */
    private fun runUiPolish(app: Context, intent: Intent) {
        Thread {
            top.nephari.data.ConversationRepo.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "seed" }
            out.put("do", what)
            try {
                when (what) {
                    "cleanup" -> {
                        val killed = mutableListOf<Long>()
                        top.nephari.data.ConversationRepo.listAll()
                            .filter { it.title == DEMO_TITLE }
                            .forEach { top.nephari.data.ConversationRepo.delete(it.id); killed += it.id }
                        out.put("deleted", org.json.JSONArray(killed))
                    }
                    "ask" -> {
                        val conv = intent.getLongExtra("conv", 0L)
                        val callId = "uipolish-ask-" + System.currentTimeMillis()
                        top.nephari.tools.AskBus.registerQuestion(
                            callId, conv,
                            listOf(
                                top.nephari.tools.AskBus.Question(
                                    "q1", "要我把这条笔记同步到「户外电源」项目记忆里吗？",
                                    listOf("要", "先不要"), top.nephari.tools.AskBus.SelectionType.SINGLE,
                                ),
                            ),
                        )
                        out.put("convId", conv)
                        out.put("callId", callId)
                        out.put("liveAsks", top.nephari.tools.AskBus.liveAsks().size)
                    }
                    else -> {
                        // 先清旧的演示会话（幂等）
                        top.nephari.data.ConversationRepo.listAll()
                            .filter { it.title == DEMO_TITLE }
                            .forEach { top.nephari.data.ConversationRepo.delete(it.id) }
                        val conv = top.nephari.data.ConversationRepo.newConversation(DEMO_TITLE)
                        top.nephari.data.ConversationRepo.append(conv, top.nephari.engine.ChatMsg("user", "跑一下 uname -a，顺便看看记忆里「户外电源」的事"))
                        top.nephari.data.ConversationRepo.append(conv, top.nephari.engine.ChatMsg("assistant", "好嘞，我先跑命令、再检索记忆。"))
                        // ① 药丸 · 成功（exec）
                        top.nephari.data.ConversationRepo.appendTool(
                            conv, "exec", "uname -a",
                            "Linux localhost 5.10.198-android13-8-00003-g... aarch64 Toybox",
                            "{\"exit\":0,\"ms\":180,\"timeout\":false}",
                        )
                        // ② 药丸 · 失败（非 0 退出码）
                        top.nephari.data.ConversationRepo.appendTool(
                            conv, "host.exec", "ls /nonexistent-dir",
                            "ls: /nonexistent-dir: No such file or directory",
                            "{\"exit\":1,\"ms\":90,\"timeout\":false}",
                        )
                        // ③ 记忆卡 · 写入
                        top.nephari.data.ConversationRepo.appendTool(
                            conv, "memory_write",
                            "{\"content\":\"户外移动电源项目：24V 系统 + XT90 双向切换，采购进行中\",\"main\":false}",
                            "已记下 id=101；可见=私有（★ 默认私有）。当前 101 条（核心 6 / 按需 95）。",
                            "{\"exit\":0,\"ms\":30,\"timeout\":false}",
                        )
                        // ④ 记忆卡 · 检索命中
                        val hits = "找到 2 条（本次上限 10；每条至多 200 token，长条已截断；全文可用 id 定位）：\n" +
                            "- [101] 户外移动电源项目：24V 系统 + XT90 双向切换 〔私有〕\n" +
                            "- [88] 24V 主回路保险丝选型（ANL 200A） 〔共享给 [助手]〕\n" +
                            "（要改自己的：memory_update id + content；要共享：memory_share id + targets）"
                        top.nephari.data.ConversationRepo.appendTool(
                            conv, "memory_search", "{\"query\":\"户外电源\"}", hits,
                            "{\"exit\":0,\"ms\":40,\"timeout\":false}",
                        )
                        // ⑤ 表格卡（markdown 表 ⇒ 渲染成表格，✗ 不原样吐竖线）
                        val table = "下面是从项目笔记里整理出来的采购清单：\n" +
                            "| 位置 | 类型 | 数量 |\n" +
                            "| --- | --- | --- |\n" +
                            "| XT90 双向切换 | 直流接触器 | 2 |\n" +
                            "| 主回路保险 | ANL 保险丝 | 1 |\n" +
                            "| 电池组 | 磷酸铁锂 24V | 1 |\n"
                        top.nephari.data.ConversationRepo.appendTool(
                            conv, "exec", "cat 采购清单.md", table,
                            "{\"exit\":0,\"ms\":120,\"timeout\":false}",
                        )
                        // ⑥ 许可卡（★ 仍要显眼 —— ✗ 不许被收成小药丸）
                        top.nephari.data.ConversationRepo.appendTool(
                            conv, "ui.click", "{\"selector\":{\"text\":\"设置\"}}",
                            "本次被跳过：`ui.click`（触屏类）—— 本次调用你选了「跳过」⇒ 如实不执行",
                            "{\"exit\":0,\"ms\":10,\"timeout\":false}",
                        )
                        out.put("convId", conv)
                        out.put("title", DEMO_TITLE)
                        out.put("rows", 8)
                    }
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "UIPOLISH[$what] ⇒ $text")
            runCatching { File(app.filesDir, "last-uipolish.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r218（乙-27）· **对话返回体验三件套**验收钩子（无模型也能截图 / 录屏）
     *
     *   为什么需要它：两台真机都没配模型 ⇒ 等待期/流式 的现场造不出来。
     *   本钩子把**合成的 [top.nephari.engine.AgentEvent]** 送进 `ui/UiAnimBus` —— 聊天页对它的消费
     *   与「真模型事件」**同一条路**（同类型、同 handleEvent），✗ 不是旁路。
     *
     *   # 现建演示会话（标题 ANIM_TITLE）并起聊天页（真路渲染）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_ANIM --es do stream
     *   ... --es do stage     # 只发「在想…」并留 8 秒（够截骨架占位）
     *   ... --es do tool      # 在想 → 工具进行中（转圈）→ 回写成功 → 再在想 → 流式 → 完成
     *   ... --es do timing --ei chunks 60         # 判据⑥：首字/完成时间（配合动画开关对比）
     *   ... --es do cleanup                       # 删演示会话
     *   [--es text "…"] [--ei chunks 28] [--ei gap 70]
     *
     * 结果 → <filesDir>/last-anim.json（另打 log tag=NephosTest / NephosAnim）
     * ★ 硬约束：本钩子**不新增任何定时/闹铟**（只是 Thread.sleep，跑完就结束）
     */
    private fun runAnim(app: Context, intent: Intent) {
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "stream" }
        val text = intent.getStringExtra("text")
            ?: "这是流式上屏的演示：文字先到先显示，末尾光标在写的时候会闪一下；写完光标收掉。"
        val chunks = intent.getIntExtra("chunks", 28).coerceIn(4, 400)
        val gap = intent.getIntExtra("gap", 70).coerceIn(0, 2000).toLong()
        Thread {
            top.nephari.Prefs.init(app)
            top.nephari.data.ConversationRepo.init(app)
            top.nephari.engine.AgentEngine.init(app)
            val out = org.json.JSONObject()
            out.put("do", what)
            try {
                if (what == "cleanup") {
                    val killed = mutableListOf<Long>()
                    top.nephari.data.ConversationRepo.listAll()
                        .filter { it.title == ANIM_TITLE }
                        .forEach { top.nephari.data.ConversationRepo.delete(it.id); killed += it.id }
                    out.put("deleted", org.json.JSONArray(killed))
                } else if (what == "off") {
                    // 收掉阶段（走同一事件：AssistantDone ⇒ 完成 → 短暂后收）
                    top.nephari.ui.UiAnimBus.emit(top.nephari.engine.AgentEvent.AssistantDone(""))
                } else if (what == "avatar" || what == "avataroff") {
                    // ★★ r218（乙-27 · 第 4 件）：给**当前人格**挂/清一张本地头像
                    //   走的就是 [PersonaStore.setAvatarFromFile]（拷进 files/personas/ ＋ 图片校验）
                    val pid = top.nephari.data.PersonaStore.activeId()
                    if (what == "avataroff") {
                        top.nephari.data.PersonaStore.clearAvatar(app, pid)
                        out.put("cleared", pid)
                    } else {
                        val bmp = android.graphics.Bitmap.createBitmap(160, 160, android.graphics.Bitmap.Config.ARGB_8888)
                        val cv = android.graphics.Canvas(bmp)
                        cv.drawColor(android.graphics.Color.parseColor("#1E88E5"))
                        val pt = android.graphics.Paint().apply {
                            color = android.graphics.Color.WHITE; textSize = 96f; isAntiAlias = true
                            textAlign = android.graphics.Paint.Align.CENTER
                        }
                        cv.drawText("云", 80f, 118f, pt)
                        val f = File(app.cacheDir, "anim-avatar.png")
                        f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                        val path = top.nephari.data.PersonaStore.setAvatarFromFile(app, pid, f)
                        out.put("personaId", pid); out.put("avatarPath", path ?: "null")
                    }
                    top.nephari.ui.ChatUiState.bump()   // ★ 改完立刻生效（判据⑨）
                    var conv = top.nephari.data.ConversationRepo.listAll()
                        .firstOrNull { it.title == ANIM_TITLE }?.id ?: 0L
                    if (conv == 0L) {
                        conv = top.nephari.data.ConversationRepo.newConversation(ANIM_TITLE)
                        top.nephari.data.ConversationRepo.append(
                            conv, top.nephari.engine.ChatMsg("user", "（头像验收）看看气泡旁的头像"),
                        )
                        top.nephari.data.ConversationRepo.append(
                            conv,
                            top.nephari.engine.ChatMsg("assistant", "助手说了这一句 —— 我的头像在气泡左边（当前人格头像）。"),
                        )
                    }
                    out.put("convId", conv)
                    runCatching {
                        app.startActivity(
                            Intent(app, top.nephari.MainActivity::class.java)
                                .putExtra("go", "chat").putExtra("conv", conv)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                } else {
                    // 幂等：先清旧的演示会话
                    top.nephari.data.ConversationRepo.listAll()
                        .filter { it.title == ANIM_TITLE }
                        .forEach { top.nephari.data.ConversationRepo.delete(it.id) }
                    val conv = top.nephari.data.ConversationRepo.newConversation(ANIM_TITLE)
                    top.nephari.data.ConversationRepo.append(
                        conv, top.nephari.engine.ChatMsg("user", "（动画验收）演示等待期 / 流式 / 工具进行中"),
                    )
                    out.put("convId", conv); out.put("title", ANIM_TITLE)
                    // 起聊天页（真路）：契约与 r216/乙-10 一致 —— `--es go chat --el conv <id>`
                    runCatching {
                        app.startActivity(
                            Intent(app, top.nephari.MainActivity::class.java)
                                .putExtra("go", "chat").putExtra("conv", conv)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                    Thread.sleep(1600)   // 等页面组合 + 订阅 UiAnimBus
                    val bus = top.nephari.ui.UiAnimBus
                    when (what) {
                        "stage" -> {
                            bus.t0 = System.currentTimeMillis()
                            bus.emit(top.nephari.engine.AgentEvent.Thinking(1))
                            out.put("emitted", "thinking only（留 8 秒 ⇒ 够截骨架占位）")
                            Thread.sleep(8000)
                            bus.emit(top.nephari.engine.AgentEvent.AssistantDone(""))
                        }
                        "tool" -> {
                            bus.t0 = System.currentTimeMillis()
                            bus.emit(top.nephari.engine.AgentEvent.Thinking(1)); Thread.sleep(700)
                            bus.emit(top.nephari.engine.AgentEvent.ToolStarted("exec", "uname -a", "anim-1")); Thread.sleep(1800)
                            val r = top.nephari.tools.ExecTool.Result(
                                "uname -a", 0, "Linux localhost 5.10.198-android13 aarch64 Toybox", false, 1800,
                            )
                            bus.emit(top.nephari.engine.AgentEvent.ToolFinished("exec", r, "anim-1"))
                            top.nephari.data.ConversationRepo.appendTool(
                                conv, "exec", "uname -a", r.output,
                                "{\"exit\":0,\"ms\":1800,\"timeout\":false}", "anim-1",
                            )
                            Thread.sleep(500)
                            bus.emit(top.nephari.engine.AgentEvent.Thinking(2)); Thread.sleep(600)
                            emitChunks(text, chunks, gap)
                            bus.emit(top.nephari.engine.AgentEvent.AssistantDone(text))
                            top.nephari.data.ConversationRepo.append(conv, top.nephari.engine.ChatMsg("assistant", text))
                            out.put("emitted", "tool+stream")
                        }
                        "timing" -> {
                            bus.t0 = System.currentTimeMillis()
                            out.put("t0", bus.t0); out.put("chunks", chunks)
                            bus.emit(top.nephari.engine.AgentEvent.Thinking(1))
                            emitChunks(text, chunks, 0)
                            bus.emit(top.nephari.engine.AgentEvent.AssistantDone(text))
                            Thread.sleep(600)
                            out.put("emitted", "timing n=$chunks gap=0")
                        }
                        else -> {
                            bus.t0 = System.currentTimeMillis()
                            out.put("t0", bus.t0); out.put("chunks", chunks); out.put("gap", gap)
                            bus.emit(top.nephari.engine.AgentEvent.Thinking(1)); Thread.sleep(1200)
                            emitChunks(text, chunks, gap)
                            bus.emit(top.nephari.engine.AgentEvent.AssistantDone(text))
                            top.nephari.data.ConversationRepo.append(conv, top.nephari.engine.ChatMsg("assistant", text))
                            out.put("emitted", "stream n=$chunks gap=$gap")
                        }
                    }
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val s = out.toString()
            Log.i(TAG, "ANIM[$what] ⇒ $s")
            runCatching { File(app.filesDir, "last-anim.json").writeText(s + "\n") }
        }.start()
    }

    /** ★ r218：把 text 切成 chunks 块逐块送（模拟流式增量） */
    private fun emitChunks(text: String, chunks: Int, gapMs: Long) {
        val per = (text.length / chunks).coerceAtLeast(1)
        var i = 0
        while (i < text.length) {
            val end = (i + per).coerceAtMost(text.length)
            top.nephari.ui.UiAnimBus.emit(top.nephari.engine.AgentEvent.AssistantChunk(text.substring(i, end)))
            i = end
            if (gapMs > 0) Thread.sleep(gapMs)
        }
    }

    /**
     * ★★ r224（乙-34 · A13 个性化主题）自检钩子 —— 三台脚本化验收用（UI 也能点，双路取证）
     *
     *   # 当前主题（含生效色板 + 面 alpha）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_THEME --es do dump
     *   ... --es do colors        # 当前方案的关键槽位色（证明"换种子色 ⇒ 全局跟变"）
     *   ... --es do setmode --ei mode 0|1|2
     *   ... --es do setpalette --es id blue|violet|... |custom|dynamic
     *   ... --es do setseed --es hex 6C4AB6
     *   ... --es do setbg --es kind solid|gradient|image|none [--es c1 RRGGBB] [--es c2 RRGGBB]
     *   ... --es do setopacity --ei pct 0..100
     *   ... --es do setscrim --ei pct 0..100
     *   ... --es do setglobal --ez on true|false
     *   ... --es do image --es src /data/local/tmp/x.png   # 拷进 filesDir 并设为背景图（SAF 不便脚本化）
     *   ... --es do save --es name 名字 / --es do switch --es id xxx / --es do list / --es do reset
     *
     * ★★ r225（乙-35 · A14）玻璃层：
     *   ... --es do setglass --es kind off|blur|clear|tea    # 玻璃类型（茶色=透明玻璃+茶色tint）
     *   ... --es do setglassalpha --ei pct 5..85              # 玻璃不透明度（厚度）
     *   ... --es do settint --es kind none|tea|custom [--es hex RRGGBB] [--ei amount 0..100]
     *   ... --es do glassy                                    # 玻璃字段 + 本机是否支持真模糊
     *   ... --es do glassfallback --ez on true|false           # ★ 验收模拟"不支持真模糊"⇒ 看降级（✗ 不落库）
     */
    private fun runTheme(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            top.nephari.ui.ThemeStore.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty()
            out.put("do", what)
            try {
                when (what) {
                    "dump" -> {
                        out.put("current", top.nephari.ui.ThemeStore.line())
                        out.put("all", org.json.JSONArray(top.nephari.ui.ThemeStore.all.map { it.name }))
                        out.put("active", top.nephari.ui.ThemeStore.current.id)
                    }
                    "list" -> {
                        val arr = org.json.JSONArray()
                        top.nephari.ui.ThemeStore.all.forEach { t ->
                            arr.put(org.json.JSONObject().apply {
                                put("id", t.id); put("name", t.name); put("mode", t.mode)
                                put("paletteId", t.paletteId); put("bgKind", t.bgKind.id)
                                put("opacity", t.opacity); put("globalBg", t.globalBg)
                            })
                        }
                        out.put("themes", arr)
                        out.put("active", top.nephari.ui.ThemeStore.current.id)
                    }
                    "colors" -> out.put("colors", themeColorsJson(app))
                    "setmode" -> {
                        val m = intent.getIntExtra("mode", 0)
                        top.nephari.ui.ThemeStore.patch { it.copy(mode = m) }
                        out.put("mode", m)
                    }
                    "setpalette" -> {
                        val id = intent.getStringExtra("id") ?: "dynamic"
                        top.nephari.ui.ThemeStore.patch {
                            it.copy(paletteId = id, seed = top.nephari.ui.ThemeStore.paletteOf(id).seed.takeIf { s -> s != 0L } ?: it.seed)
                        }
                        out.put("paletteId", id)
                    }
                    "setseed" -> {
                        val hex = intent.getStringExtra("hex")?.removePrefix("#") ?: ""
                        val seed = hex.toLong(16) or 0xFF000000L
                        top.nephari.ui.ThemeStore.patch { it.copy(paletteId = "custom", seed = seed) }
                        out.put("seed", top.nephari.ui.ThemeStore.hex(seed))
                    }
                    "setbg" -> {
                        val kind = top.nephari.ui.BgKind.of(intent.getStringExtra("kind"))
                        val c1 = intent.getStringExtra("c1")?.removePrefix("#")?.toLongOrNull(16)
                        val c2 = intent.getStringExtra("c2")?.removePrefix("#")?.toLongOrNull(16)
                        top.nephari.ui.ThemeStore.patch {
                            it.copy(
                                bgKind = kind,
                                bg1 = c1?.let { v -> v or 0xFF000000L } ?: it.bg1,
                                bg2 = c2?.let { v -> v or 0xFF000000L } ?: it.bg2,
                            )
                        }
                        out.put("bgKind", kind.id)
                    }
                    "setopacity" -> {
                        val p = intent.getIntExtra("pct", 100).coerceIn(0, 100)
                        top.nephari.ui.ThemeStore.patch { it.copy(opacity = p) }
                        out.put("opacity", p)
                    }
                    "setscrim" -> {
                        val p = intent.getIntExtra("pct", 40).coerceIn(0, 100)
                        val m = intent.getStringExtra("mode")?.lowercase()
                        top.nephari.ui.ThemeStore.patch {
                            var r = it
                            if (m == null || m == "both" || m == "light") r = r.copy(scrimLight = p)
                            if (m == null || m == "both" || m == "dark") r = r.copy(scrimDark = p)
                            r
                        }
                        out.put("scrim", p); out.put("mode", m ?: "both")
                    }
                    "setglobal" -> {
                        val on = intent.getBooleanExtra("on", true)
                        top.nephari.ui.ThemeStore.patch { it.copy(globalBg = on) }
                        out.put("globalBg", on)
                    }
                    // ★★ r228：大面积换色（中性面彩度）—— ★ 亮/暗各一档（--es mode light|dark|both）
                    "setneutral" -> {
                        val p = intent.getIntExtra("pct", 40).coerceIn(0, 100)
                        val m = intent.getStringExtra("mode")?.lowercase()
                        top.nephari.ui.ThemeStore.patch {
                            var r = it
                            if (m == null || m == "both" || m == "light") r = r.copy(neutralChromaLight = p)
                            if (m == null || m == "both" || m == "dark") r = r.copy(neutralChromaDark = p)
                            r
                        }
                        out.put("neutralChroma", p); out.put("mode", m ?: "both")
                    }
                    // ★★ r228：字体颜色（跟随 / 自定义）—— ★ 亮/暗各一份（--es mode light|dark|both）
                    "settext" -> {
                        val kind = intent.getStringExtra("kind") ?: "follow"
                        val m = intent.getStringExtra("mode")?.lowercase()
                        val hex = intent.getStringExtra("hex")?.removePrefix("#")?.toLongOrNull(16)
                        top.nephari.ui.ThemeStore.patch {
                            var r = it.copy(textKind = kind)
                            val v = hex?.let { x -> x or 0xFF000000L }
                            if (v != null) {
                                if (m == null || m == "both" || m == "light") r = r.copy(textColorLight = v)
                                if (m == null || m == "both" || m == "dark") r = r.copy(textColorDark = v)
                            }
                            r
                        }
                        out.put("textKind", kind); out.put("mode", m ?: "both")
                    }
                    // ★★ r228：字体颜色对比度自检（WCAG，正文目标 4.5:1）—— 可按模式查（--es mode light|dark）
                    "textcontrast" -> {
                        val t = top.nephari.ui.ThemeStore.current
                        val night = (app.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
                        val m = intent.getStringExtra("mode")?.lowercase()
                        val dark = when (m) { "dark" -> true; "light" -> false
                            else -> when (t.mode) { 1 -> true; 2 -> false; else -> night } }
                        val bg = top.nephari.ui.ThemeColor.baseScheme(t, dark, app).background
                        fun hx(c: androidx.compose.ui.graphics.Color) = "#%02X%02X%02X".format(
                            (c.red * 255f).toInt() and 0xFF, (c.green * 255f).toInt() and 0xFF, (c.blue * 255f).toInt() and 0xFF,
                        )
                        val chosen = t.textColor(dark)
                        val want = if (chosen != 0L) androidx.compose.ui.graphics.Color(chosen.toInt()) else bg
                        val ratio = top.nephari.ui.ThemeColor.contrastRatio(want, bg)
                        out.put("dark", dark)
                        out.put("textKind", t.textKind)
                        out.put("textColor", hx(androidx.compose.ui.graphics.Color(if (chosen != 0L) chosen.toInt() else 0xFF000000.toInt())))
                        out.put("bg", hx(bg))
                        out.put("ratio", ratio)
                        out.put("insufficient", ratio < 4.5)
                    }
                    "image" -> {
                        val src = intent.getStringExtra("src") ?: ""
                        val f = File(src)
                        if (!f.exists()) { out.put("error", "源图不存在：$src") }
                        else {
                            val dst = File(app.filesDir, "bg-test.png")
                            f.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                            top.nephari.ui.BgImageCache.clear()
                            top.nephari.ui.ThemeStore.patch { it.copy(bgKind = top.nephari.ui.BgKind.IMAGE, bgImage = dst.absolutePath) }
                            out.put("bgImage", dst.absolutePath)
                            out.put("bytes", dst.length())
                        }
                    }
                    "save" -> {
                        val n = intent.getStringExtra("name") ?: ""
                        top.nephari.ui.ThemeStore.saveAs(n)
                        out.put("saved", top.nephari.ui.ThemeStore.current.name)
                        out.put("count", top.nephari.ui.ThemeStore.all.size)
                    }
                    "switch" -> {
                        top.nephari.ui.ThemeStore.switchTo(intent.getStringExtra("id") ?: "")
                        out.put("active", top.nephari.ui.ThemeStore.current.id)
                    }
                    "reset" -> { top.nephari.ui.ThemeStore.reset(); out.put("ok", true) }
                    "cachestat" -> {
                        out.put("hits", top.nephari.ui.BgImageCache.hits)
                        out.put("loads", top.nephari.ui.BgImageCache.loads)
                    }
                    // ★★ r225（乙-35 · A14）：玻璃层（毛玻璃/透明玻璃/茶色玻璃 + 色调 + 浓度）
                    "setglass" -> {
                        when (intent.getStringExtra("kind")?.lowercase()) {
                            "off" -> top.nephari.ui.ThemeStore.patch { it.copy(glassOn = false) }
                            "blur" -> top.nephari.ui.ThemeStore.patch { it.copy(glassOn = true, glassBlur = true) }
                            "clear" -> top.nephari.ui.ThemeStore.patch { it.copy(glassOn = true, glassBlur = false, tintKind = "none") }
                            "tea" -> top.nephari.ui.ThemeStore.patch { it.copy(glassOn = true, glassBlur = false, tintKind = "tea") }
                            else -> out.put("error", "kind 要 off|blur|clear|tea")
                        }
                        out.put("kind", intent.getStringExtra("kind"))
                    }
                    "setglassalpha" -> {
                        val p = intent.getIntExtra("pct", 32).coerceIn(5, 85)
                        val m = intent.getStringExtra("mode")?.lowercase()
                        top.nephari.ui.ThemeStore.patch {
                            var r = it
                            if (m == null || m == "both" || m == "light") r = r.copy(glassAlphaLight = p)
                            if (m == null || m == "both" || m == "dark") r = r.copy(glassAlphaDark = p)
                            r
                        }
                        out.put("glassAlpha", p); out.put("mode", m ?: "both")
                    }
                    "settint" -> {
                        val kind = intent.getStringExtra("kind") ?: "none"
                        val hex = intent.getStringExtra("hex")?.removePrefix("#")?.toLongOrNull(16)
                        val amount = intent.getIntExtra("amount", -1)
                        top.nephari.ui.ThemeStore.patch {
                            it.copy(
                                tintKind = kind,
                                tint = hex?.let { v -> v or 0xFF000000L } ?: it.tint,
                                tintAmount = if (amount >= 0) amount.coerceIn(0, 100) else it.tintAmount,
                            )
                        }
                        out.put("tintKind", kind)
                    }
                    "glassy" -> {
                        val g = top.nephari.ui.ThemeStore.current
                        out.put("glassOn", g.glassOn); out.put("glassBlur", g.glassBlur)
                        out.put("glassAlphaLight", g.glassAlphaLight); out.put("glassAlphaDark", g.glassAlphaDark); out.put("tintKind", g.tintKind)
                        // ★★ r228：玻璃×主题×暗色 —— 实际生效的 spec（含实心自动关 blur）
                        run {
                            val night2 = (app.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
                            val dark2 = when (g.mode) { 1 -> true; 2 -> false; else -> night2 }
                            val accent = top.nephari.ui.ThemeColor.baseScheme(g, dark2, app).primary
                            val sp = g.glassSpec(dark2, accent)
                            out.put("specDark", dark2)
                            out.put("specBlurActive", sp.blurActive)
                            out.put("specSolid", sp.solid)
                            out.put("specAlpha", sp.alpha)
                            out.put("specTint", sp.tint?.let { c -> "#%02X%02X%02X".format((c.red * 255f).toInt() and 0xFF, (c.green * 255f).toInt() and 0xFF, (c.blue * 255f).toInt() and 0xFF) })
                        }
                        out.put("tint", top.nephari.ui.ThemeStore.hex(if (g.tint != 0L) g.tint else 0xFFA9714B))
                        out.put("tintAmount", g.tintAmount)
                        out.put("sdk", android.os.Build.VERSION.SDK_INT)
                        out.put("blurSupported", top.nephari.ui.blurSupported())
                        out.put("forceFallback", top.nephari.ui.GlassDebug.forceFallback)
                        out.put("blurUsable", top.nephari.ui.blurUsable())
                        out.put("supportLine", top.nephari.ui.glassSupportLine())
                    }
                    "glassfallback" -> {
                        val on = intent.getBooleanExtra("on", false)
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            top.nephari.ui.GlassDebug.forceFallback = on
                        }
                        out.put("forceFallback", on)
                        out.put("note", "★ 验收模拟：仅本次运行生效，✗ 不落库；设置页会如实标注")
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            out.put("line", top.nephari.ui.ThemeStore.line())
            val s = out.toString()
            Log.i(TAG, "THEME[$what] ⇒ $s")
            runCatching { File(app.filesDir, "last-theme.json").writeText(s + "\n") }
        }.start()
    }

    /** 当前方案的关键槽位色（十六进制）—— 证明"换种子色 ⇒ 整套跟变" */
    private fun themeColorsJson(ctx: android.content.Context): org.json.JSONObject {
        val t = top.nephari.ui.ThemeStore.current
        val dark = when (t.mode) { 1 -> true; 2 -> false; else -> false }
        val sc = top.nephari.ui.ThemeColor.baseScheme(t, dark, ctx)
        fun h(c: androidx.compose.ui.graphics.Color): String {
            val r = (c.red * 255f).toInt() and 0xFF
            val g = (c.green * 255f).toInt() and 0xFF
            val b = (c.blue * 255f).toInt() and 0xFF
            return "#%02X%02X%02X".format(r, g, b)
        }
        return org.json.JSONObject().apply {
            put("paletteId", t.paletteId); put("seed", top.nephari.ui.ThemeStore.hex(t.seed))
            put("neutralChroma", t.neutralChroma(dark))
            put("textKind", t.textKind)
            put("dark", dark)
            put("primary", h(sc.primary)); put("secondary", h(sc.secondary)); put("tertiary", h(sc.tertiary))
            put("onPrimary", h(sc.onPrimary)); put("surface", h(sc.surface)); put("onSurface", h(sc.onSurface))
            put("background", h(sc.background)); put("onBackground", h(sc.onBackground))
            put("surfaceVariant", h(sc.surfaceVariant))
            put("surfaceContainerHighest", h(sc.surfaceContainerHighest))
        }
    }

    // ==================== ★★ r229（乙-40 · A4）：导出会话自检 ====================

    /**
     * 导出会话自检（真机验收用；✗ 不绕任何闸 —— 只是“嗂输入/看输出”）
     *
     *   # 造演示会话（含工具调用 + 附件占位）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_EXPORT --es do seed --ei turns 4
     *   # 三种格式各导一次（省略 conv ⇒ 用最近的“导出验收”会话）
     *   ... -a top.nephari.TEST_EXPORT --es do md   | txt | json   [--el conv N]
     *   # 长图
     *   ... -a top.nephari.TEST_EXPORT --es do image [--el conv N]
     *   # 批量（单文件合并 + zip）
     *   ... -a top.nephari.TEST_EXPORT --es do batch
     *   # 大会话（≥5万字/100+轮）不 OOM、给数字
     *   ... -a top.nephari.TEST_EXPORT --es do big --ei turns 120
     *   # 清理
     *   ... -a top.nephari.TEST_EXPORT --es do cleanup
     *
     * 结果 → <filesDir>/last-export.json（另打 log tag=NephosTest）
     */
    /**
     * ★★ r232（乙-43 · A3）：**收藏 / 文件夹**自检钩子（真机验收用）。
     *
     *   # 现状
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_FAV --es do status
     *   # 种一条演示会话（含 n 轮 user/assistant）⇒ 返回 conv + 消息 id 列表
     *   ... -a top.nephari.TEST_FAV --es do seed [--ei turns 3]
     *   # 收藏 / 取消收藏一条消息
     *   ... -a top.nephari.TEST_FAV --es do fav   --ei conv <id> --ei msg <mid>
     *   ... -a top.nephari.TEST_FAV --es do unfav --ei conv <id> --ei msg <mid>
     *   # 收藏列表（可按会话/时间筛）
     *   ... -a top.nephari.TEST_FAV --es do list [--ei conv <id>] [--es sort time|timeasc|conv]
     *   # ★ r254：收藏页排序口径落盘读 / 写（time|timeasc|conv）
     *   ... -a top.nephari.TEST_FAV --es do getsort
     *   ... -a top.nephari.TEST_FAV --es do setsort --es v timeasc
     *   # 会话级组织
     *   ... -a top.nephari.TEST_FAV --es do pin     --ei conv <id> [--ei on 1|0]
     *   ... -a top.nephari.TEST_FAV --es do archive --ei conv <id> [--ei on 1|0]
     *   ... -a top.nephari.TEST_FAV --es do folder-new    --es name 验收夹
     *   ... -a top.nephari.TEST_FAV --es do folder-rename --ei folder <id> --es name 新名
     *   ... -a top.nephari.TEST_FAV --es do folder-del    --ei folder <id>
     *   ... -a top.nephari.TEST_FAV --es do folder-move   --ei conv <id> --ei folder <id>
     *   ... -a top.nephari.TEST_FAV --es do folders
     *   # 持久化：新开一个库实例重读（证数据在盘上、✗ 不在内存）
     *   ... -a top.nephari.TEST_FAV --es do reopen
     *   # 备份往返：导出→改动→全量还原⇒回到导出时（证 收藏/文件夹 随备份走）
     *   ... -a top.nephari.TEST_FAV --es do backup-rt
     *   # 清理测试数据（按标题前缀 / 摘录标记 / 文件夹名标记）
     *   ... -a top.nephari.TEST_FAV --es do cleanup
     *
     * 结果 → <filesDir>/last-fav.json（另打 log tag=NephosTest）
     */
    private fun runFav(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.data.PersonaStore.init(app) }
            top.nephari.data.ConversationRepo.init(app)
            top.nephari.data.FavoritesRepo.init(app)
            top.nephari.data.ConvFolderRepo.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            val C = top.nephari.data.ConversationRepo
            val F = top.nephari.data.FavoritesRepo
            val D = top.nephari.data.ConvFolderRepo
            try {
                when (what) {
                    "status" -> {
                        out.put("favorites", F.count())
                        out.put("folders", D.count())
                        out.put("dbVersion", top.nephari.data.NephariDb.VERSION)
                        out.put("activePersona", top.nephari.data.PersonaStore.activeId())
                        val all = C.listAll()
                        val cv = org.json.JSONArray()
                        all.filter { it.title.startsWith(TITLE_MARK) }.forEach { c ->
                            cv.put(org.json.JSONObject().apply {
                                put("conv", c.id); put("title", c.title); put("favs", F.countFor(c.id))
                                put("pinned", c.pinned); put("archived", c.archived); put("folderId", c.folderId)
                                put("persona", C.personaOf(c.id))
                            })
                        }
                        out.put("testConvs", cv)
                    }
                    "convs" -> {
                        // ★ 当前人格的会话列表（与 UI 同一条读法）—— 排查/演示用
                        val a = org.json.JSONArray()
                        C.list().forEach { c -> a.put(org.json.JSONObject().apply {
                            put("conv", c.id); put("title", c.title); put("pinned", c.pinned)
                            put("archived", c.archived); put("folderId", c.folderId); put("msgs", c.count)
                        }) }
                        out.put("activePersona", top.nephari.data.PersonaStore.activeId())
                        out.put("count", a.length()); out.put("items", a)
                    }
                    "seed" -> {
                        val turns = intent.getIntExtra("turns", 3).coerceIn(1, 50)
                        val cid = C.newConversation(TITLE_MARK + "·" + System.currentTimeMillis())
                        val ids = org.json.JSONArray()
                        for (t in 1..turns) {
                            val um = C.append(cid, top.nephari.engine.ChatMsg(role = "user", content = "$MARK 用户第 $t 句 · ${System.currentTimeMillis()}"))
                            ids.put(org.json.JSONObject().put("role", "user").put("msg", um))
                            val am = C.append(cid, top.nephari.engine.ChatMsg(role = "assistant", content = "$MARK 助手第 $t 段 · ${System.currentTimeMillis()}"))
                            ids.put(org.json.JSONObject().put("role", "assistant").put("msg", am))
                        }
                        out.put("conv", cid); out.put("title", C.title(cid)); out.put("ids", ids)
                    }
                    "fav", "unfav", "toggle" -> {
                        val cid = intent.getLongExtra("conv", 0L)
                        val mid = intent.getLongExtra("msg", 0L)
                        val m = C.messages(cid).firstOrNull { it.id == mid }
                        if (what == "unfav") {
                            out.put("removed", F.remove(cid, mid))
                        } else if (m == null) {
                            out.put("ok", false); out.put("error", "找不到消息 conv=$cid msg=$mid")
                        } else {
                            val nowFav = F.toggle(cid, mid, m.seq, m.role, m.content)
                            out.put("ok", true); out.put("fav", nowFav); out.put("role", m.role)
                            out.put("excerpt", m.content.take(60))
                        }
                        out.put("conv", cid); out.put("msg", mid); out.put("total", F.count())
                    }
                    "list" -> {
                        val cid = intent.getLongExtra("conv", 0L).takeIf { it > 0 }
                        val sort = when (intent.getStringExtra("sort")?.lowercase()) {
                            "timeasc", "asc" -> top.nephari.data.FavoritesRepo.Sort.TIME_ASC
                            "conv", "byconv" -> top.nephari.data.FavoritesRepo.Sort.BY_CONV
                            else -> top.nephari.data.FavoritesRepo.Sort.TIME_DESC
                        }
                        val a = org.json.JSONArray()
                        F.list(cid, sort).forEach { f ->
                            a.put(org.json.JSONObject().apply {
                                put("conv", f.convId); put("msg", f.msgId); put("seq", f.seq); put("role", f.role)
                                put("excerpt", f.excerpt.take(60)); put("convTitle", f.convTitle); put("at", f.createdAt)
                            })
                        }
                        out.put("filter", cid ?: -1); out.put("sort", sort.name); out.put("count", a.length()); out.put("items", a)
                    }
                    // ★★ r254（乙-65）：收藏页排序口径的**落盘读写**（证退出再进仍生效）
                    "getsort" -> {
                        out.put("favSort", top.nephari.Prefs.favSort)
                        out.put("resolved", top.nephari.data.FavoritesRepo.sortFromKey(top.nephari.Prefs.favSort).label)
                    }
                    "setsort" -> {
                        val v = intent.getStringExtra("v")?.trim()?.lowercase().orEmpty()
                        top.nephari.Prefs.favSort = if (v in listOf("time", "timeasc", "conv")) v else "time"
                        out.put("favSort", top.nephari.Prefs.favSort)
                    }
                    "pin", "archive" -> {
                        val cid = intent.getLongExtra("conv", 0L)
                        val on = intent.getIntExtra("on", 1) == 1
                        if (what == "pin") C.setPinned(cid, on) else C.setArchived(cid, on)
                        val c = C.listAll().firstOrNull { it.id == cid }
                        out.put("conv", cid); out.put("pinned", c?.pinned ?: false); out.put("archived", c?.archived ?: false)
                    }
                    "folder-new" -> {
                        val id = D.create(intent.getStringExtra("name") ?: "验收夹")
                        out.put("folder", id)
                    }
                    "folder-rename" -> {
                        out.put("rows", D.rename(intent.getLongExtra("folder", 0L), intent.getStringExtra("name") ?: "新名"))
                    }
                    "folder-del" -> {
                        out.put("rows", D.delete(intent.getLongExtra("folder", 0L)))
                    }
                    "folder-move" -> {
                        val cid = intent.getLongExtra("conv", 0L)
                        val fid = intent.getLongExtra("folder", 0L)
                        D.moveConv(cid, fid)
                        out.put("conv", cid); out.put("folder", fid)
                        out.put("now", C.listAll().firstOrNull { it.id == cid }?.folderId ?: -1L)
                    }
                    "folders" -> {
                        val a = org.json.JSONArray()
                        D.list().forEach { f -> a.put(org.json.JSONObject().apply {
                            put("id", f.id); put("name", f.name); put("count", f.count)
                        }) }
                        out.put("count", a.length()); out.put("items", a)
                    }
                    "reopen" -> {
                        // ★ 新开一个库实例重读（证数据在盘上：✗ 不在内存）
                        val fresh = top.nephari.data.NephariDb(app).readableDatabase
                        val fv = fresh.rawQuery("SELECT COUNT(*) FROM favorites", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        val dv = fresh.rawQuery("SELECT COUNT(*) FROM conv_folders", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        val pv = fresh.rawQuery("SELECT COUNT(*) FROM conversations WHERE pinned=1", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        out.put("favFromFreshDb", fv); out.put("foldersFromFreshDb", dv); out.put("pinnedFromFreshDb", pv)
                        out.put("favFromRepo", F.count()); out.put("foldersFromRepo", D.count())
                    }
                    "backup-rt" -> {
                        val before = org.json.JSONObject().apply {
                            put("favorites", F.count()); put("folders", D.count())
                        }
                        out.put("before", before)
                        val res = top.nephari.backup.BackupManager.exportNative(app, top.nephari.backup.BackupManager.defaultOptions().copy(keys = false), pass = "", tag = "favrt")
                        out.put("exported", res.ok); out.put("file", res.file); out.put("bytes", res.bytes)
                        if (!res.ok) { out.put("error", res.error) } else {
                            val bytes = java.io.File(top.nephari.backup.BackupManager.localDir(app), res.file).readBytes()
                            // 改动：加一个文件夹 + 把第一条测试消息收藏（标记）
                            D.create(MARK + "临时候")
                            val cid = C.idsByTitlePrefix(TITLE_MARK).firstOrNull() ?: 0L
                            val m = if (cid > 0) C.messages(cid).firstOrNull() else null
                            if (m != null) F.add(cid, m.id, m.seq, m.role, MARK + "往返")
                            val mutated = org.json.JSONObject().apply { put("favorites", F.count()); put("folders", D.count()) }
                            out.put("afterMutate", mutated)
                            val rep = top.nephari.backup.BackupManager.restore(app, bytes, top.nephari.backup.BackupManager.Mode.FULL, "")
                            out.put("restoreOk", rep.ok); out.put("applied", rep.applied); out.put("restoreErr", rep.error)
                            val after = org.json.JSONObject().apply { put("favorites", F.count()); put("folders", D.count()) }
                            out.put("afterRestore", after)
                            out.put("match", before.optInt("favorites") == after.optInt("favorites") && before.optInt("folders") == after.optInt("folders"))
                        }
                    }
                    "cleanup" -> {
                        var conv = 0
                        C.idsByTitlePrefix(TITLE_MARK).forEach { C.delete(it); conv++ }
                        val fav = F.clearByExcerptMarker(MARK)
                        val fold = D.clearByNameMarker(MARK)
                        out.put("deletedConvs", conv); out.put("deletedFavs", fav); out.put("deletedFolders", fold)
                        out.put("favLeft", F.count()); out.put("foldersLeft", D.count())
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "FAV ⇒ $text")
            runCatching { File(app.filesDir, "last-fav.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r233（乙-44 · A2）：**编辑 / 重发 / 分支**自检钩子（真机验收用）。
     *
     *   # 现状
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_BRANCH --es do status
     *   # 种一条演示会话（第 1 轮给 2 个分支，第 2 轮 1 个）⇒ 返回 conv + ids
     *   ... -a top.nephari.TEST_BRANCH --es do seed [--ei turns 2]
     *   # 给某条 user 消息追加一个新分支的回答（等价「重发/编辑重跑」的**落库步骤**）
     *   ... -a top.nephari.TEST_BRANCH --es do branch --el conv <id> --el user <mid> [--es text "..."]
     *   # 全部消息（含隐藏分支）：id/seq/role/parent/branch
     *   ... -a top.nephari.TEST_BRANCH --es do list --el conv <id>
     *   # 当前可见（= 当前分支）的消息 id
     *   ... -a top.nephari.TEST_BRANCH --es do visible --el conv <id>
     *   # 切分支（落库 + 重读）
     *   ... -a top.nephari.TEST_BRANCH --es do switch --el conv <id> --el user <mid> --ei branch N
     *   # 编辑一条消息文本（等价 UI 的「就地改」）
     *   ... -a top.nephari.TEST_BRANCH --es do edit-text --el msg <mid> --es text "..."
     *   # 导出（证明导出口径 = 当前分支）
     *   ... -a top.nephari.TEST_BRANCH --es do export --el conv <id>
     *   # 收藏一条 + 列收藏（证明与新模型不冲突）
     *   ... -a top.nephari.TEST_BRANCH --es do fav --el conv <id> --el msg <mid>
     *   # 新开一个库实例重读（证数据在盘）
     *   ... -a top.nephari.TEST_BRANCH --es do reopen
     *   # 清理
     *   ... -a top.nephari.TEST_BRANCH --es do cleanup
     *
     * 结果 → <filesDir>/last-branch.json（另打 log tag=NephosTest）
     */
    private fun runBranch(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.data.PersonaStore.init(app) }
            top.nephari.data.ConversationRepo.init(app)
            top.nephari.data.FavoritesRepo.init(app)
            top.nephari.data.BranchRepo.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            val C = top.nephari.data.ConversationRepo
            val B = top.nephari.data.BranchRepo
            val F = top.nephari.data.FavoritesRepo
            try {
                when (what) {
                    "newconv" -> {
                        // ★ 建一条**空**演示会话（UI 真跑编辑/重发用；cleanup 会按标题标记删掉）
                        val cid = C.newConversation(TITLE_MARK_B + "·空")
                        out.put("conv", cid); out.put("title", C.title(cid))
                    }
                    "status" -> {
                        out.put("dbVersion", top.nephari.data.NephariDb.VERSION)
                        out.put("branchRows", B.count())
                        val cv = org.json.JSONArray()
                        C.listAll().filter { it.title.startsWith(TITLE_MARK_B) }.forEach { c ->
                            cv.put(org.json.JSONObject().apply {
                                put("conv", c.id); put("title", c.title); put("msgs", c.count)
                            })
                        }
                        out.put("testConvs", cv)
                    }
                    "seed" -> {
                        val turns = intent.getIntExtra("turns", 2).coerceIn(1, 20)
                        val cid = C.newConversation(TITLE_MARK_B + "·" + System.currentTimeMillis())
                        val ids = org.json.JSONArray()
                        for (t in 1..turns) {
                            val um = C.append(cid, top.nephari.engine.ChatMsg(role = "user", content = "$MARK_B 用户第 $t 问"))
                            ids.put(org.json.JSONObject().put("role", "user").put("msg", um).put("branch", 0))
                            // 第 1 轮：造 2 个分支（回答 A / 回答 B）；其余 1 个
                            val a0 = C.append(cid, top.nephari.engine.ChatMsg(role = "assistant", content = "$MARK_B 助手第 $t 答·原始"), parentId = um, branch = 0)
                            ids.put(org.json.JSONObject().put("role", "assistant").put("msg", a0).put("branch", 0))
                            if (t == 1) {
                                val a1 = C.append(cid, top.nephari.engine.ChatMsg(role = "assistant", content = "$MARK_B 助手第 $t 答·重发"), parentId = um, branch = 1)
                                ids.put(org.json.JSONObject().put("role", "assistant").put("msg", a1).put("branch", 1))
                                B.setActive(cid, um, 1)
                            }
                        }
                        out.put("conv", cid); out.put("title", C.title(cid)); out.put("ids", ids)
                    }
                    "branch" -> {
                        // 给某条 user 追加一个新分支回答（模拟“重发/编辑重跑”跑完后的落库）
                        val cid = intent.getLongExtra("conv", 0L)
                        val uid = intent.getLongExtra("user", 0L)
                        val txt = intent.getStringExtra("text") ?: "$MARK_B 助手·新分支"
                        val nb = C.nextBranch(cid, uid)
                        val mid = C.append(cid, top.nephari.engine.ChatMsg(role = "assistant", content = txt), parentId = uid, branch = nb)
                        B.setActive(cid, uid, nb)
                        out.put("conv", cid); out.put("user", uid); out.put("branch", nb); out.put("msg", mid)
                    }
                    "list" -> {
                        val cid = intent.getLongExtra("conv", 0L)
                        val a = org.json.JSONArray()
                        C.messagesRaw(cid).forEach { m -> a.put(org.json.JSONObject().apply {
                            put("msg", m.id); put("seq", m.seq); put("role", m.role); put("parent", m.parentId)
                            put("branch", m.branch); put("excerpt", m.content.take(24))
                        }) }
                        val st = org.json.JSONObject()
                        C.branchStates(cid).forEach { (k, v) -> st.put(k.toString(), org.json.JSONObject().put("count", v.count).put("active", v.active)) }
                        out.put("count", a.length()); out.put("all", a); out.put("branchStates", st)
                    }
                    "visible" -> {
                        val cid = intent.getLongExtra("conv", 0L)
                        val a = org.json.JSONArray()
                        C.messages(cid).forEach { m -> a.put(org.json.JSONObject().put("msg", m.id).put("role", m.role).put("parent", m.parentId).put("branch", m.branch)) }
                        out.put("conv", cid); out.put("count", a.length()); out.put("items", a)
                    }
                    "switch" -> {
                        val cid = intent.getLongExtra("conv", 0L)
                        val uid = intent.getLongExtra("user", 0L)
                        val br = intent.getIntExtra("branch", 0)
                        B.setActive(cid, uid, br)
                        val st = C.branchStates(cid)[uid]
                        val vis = C.messages(cid).filter { it.parentId == uid }.map { it.id }
                        out.put("conv", cid); out.put("user", uid); out.put("active", st?.active ?: -1)
                        out.put("visibleAssistant", org.json.JSONArray(vis))
                    }
                    "edit-text" -> {
                        val mid = intent.getLongExtra("msg", 0L)
                        val txt = intent.getStringExtra("text") ?: ""
                        out.put("msg", mid); out.put("rows", C.editMessage(mid, txt))
                        val cid = intent.getLongExtra("conv", 0L)
                        if (cid > 0L) out.put("favRows", F.updateExcerpt(cid, mid, txt))
                    }
                    "export" -> {
                        val cid = intent.getLongExtra("conv", 0L)
                        val md = top.nephari.export.SessionExport.renderText(app, cid, top.nephari.export.SessionExport.Fmt.MD)
                        out.put("conv", cid); out.put("mdBytes", md.toByteArray().size)
                        // ★ 证明导出 = 当前分支：只应出现当前选中分支的正文
                        out.put("hasBranch1", md.contains("助手第 1 答·重发"))
                        out.put("hasBranch0", md.contains("助手第 1 答·原始"))
                    }
                    "fav" -> {
                        val cid = intent.getLongExtra("conv", 0L)
                        val mid = intent.getLongExtra("msg", 0L)
                        val m = C.messagesRaw(cid).firstOrNull { it.id == mid }
                        if (m == null) { out.put("ok", false) } else {
                            val nf = F.toggle(cid, mid, m.seq, m.role, m.content)
                            out.put("ok", true); out.put("fav", nf); out.put("excerpt", m.content.take(40))
                        }
                        out.put("total", F.count())
                    }
                    "export-branch" -> {
                        // 同一条 user 消息下两个分支：分别切过后导出，正文应各自不同
                        val cid = intent.getLongExtra("conv", 0L)
                        val uid = intent.getLongExtra("user", 0L)
                        val r = org.json.JSONArray()
                        for (b in 0..1) {
                            B.setActive(cid, uid, b)
                            val md = top.nephari.export.SessionExport.renderText(app, cid, top.nephari.export.SessionExport.Fmt.MD)
                            r.put(org.json.JSONObject().put("branch", b)
                                .put("hasOriginal", md.contains("助手第 1 答·原始"))
                                .put("hasResend", md.contains("助手第 1 答·重发")))
                        }
                        out.put("conv", cid); out.put("user", uid); out.put("perBranch", r)
                    }
                    "modelsend" -> {
                        // ★ 真实模型发一条（新 user + assistant，0 号分支）——证明编辑/重发前上下文在位
                        val cid = intent.getLongExtra("conv", 0L)
                        val text = intent.getStringExtra("text") ?: "ping"
                        top.nephari.engine.AgentEngine.init(app)
                        val sess = top.nephari.engine.AgentEngine.sessionForConv(cid)
                        val mid = C.append(cid, top.nephari.engine.ChatMsg(role = "user", content = text))
                        val seen = StringBuilder()
                        sess.send(text) { ev -> if (ev is top.nephari.engine.AgentEvent.AssistantDone) seen.append(ev.fullText) }
                        val full = seen.toString()
                        val amid = C.append(cid, top.nephari.engine.ChatMsg(role = "assistant", content = full), parentId = mid, branch = 0)
                        out.put("conv", cid); out.put("user", mid); out.put("assistant", amid); out.put("branch", 0)
                        out.put("replyChars", full.length); out.put("replyHead", full.take(90))
                    }
                    "modeledit" -> {
                        // ★ 真实模型：编辑最后一条 user ⇒ 重新生成（旧回答保留为分支）
                        val cid = intent.getLongExtra("conv", 0L)
                        val text = intent.getStringExtra("text") ?: "edited"
                        val lastUser = C.messagesRaw(cid).lastOrNull { it.role == "user" }
                        if (lastUser == null) { out.put("error", "无 user 消息") } else {
                            C.editMessage(lastUser.id, text)
                            val nb = C.nextBranch(cid, lastUser.id)
                            B.setActive(cid, lastUser.id, nb)
                            top.nephari.engine.AgentEngine.init(app)
                            val sess = top.nephari.engine.AgentEngine.sessionForConv(cid)
                            val seen = StringBuilder()
                            sess.editLastUserAndRerun(text) { ev -> if (ev is top.nephari.engine.AgentEvent.AssistantDone) seen.append(ev.fullText) }
                            val full = seen.toString()
                            val amid = C.append(cid, top.nephari.engine.ChatMsg(role = "assistant", content = full), parentId = lastUser.id, branch = nb)
                            out.put("conv", cid); out.put("user", lastUser.id); out.put("assistant", amid); out.put("branch", nb)
                            out.put("replyChars", full.length); out.put("replyHead", full.take(90))
                        }
                    }
                    "modelregen" -> {
                        // ★ 真实模型：重发（重新生成）—— 旧回答保留为分支
                        val cid = intent.getLongExtra("conv", 0L)
                        val lastUser = C.messagesRaw(cid).lastOrNull { it.role == "user" }
                        if (lastUser == null) { out.put("error", "无 user 消息") } else {
                            val nb = C.nextBranch(cid, lastUser.id)
                            B.setActive(cid, lastUser.id, nb)
                            top.nephari.engine.AgentEngine.init(app)
                            val sess = top.nephari.engine.AgentEngine.sessionForConv(cid)
                            val seen = StringBuilder()
                            sess.regenerate { ev -> if (ev is top.nephari.engine.AgentEvent.AssistantDone) seen.append(ev.fullText) }
                            val full = seen.toString()
                            val amid = C.append(cid, top.nephari.engine.ChatMsg(role = "assistant", content = full), parentId = lastUser.id, branch = nb)
                            out.put("conv", cid); out.put("user", lastUser.id); out.put("assistant", amid); out.put("branch", nb)
                            out.put("replyChars", full.length); out.put("replyHead", full.take(90))
                        }
                    }
                    "reopen" -> {
                        val fresh = top.nephari.data.NephariDb(app).readableDatabase
                        val bv = fresh.rawQuery("SELECT COUNT(*) FROM branch_active", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        val mv = fresh.rawQuery("SELECT COUNT(*) FROM messages WHERE branch>0", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        out.put("branchRowsFromFreshDb", bv); out.put("branch1MsgsFromFreshDb", mv)
                        out.put("branchRowsFromRepo", B.count())
                    }
                    "cleanup" -> {
                        var conv = 0; var favs = 0
                        C.idsByTitlePrefix(TITLE_MARK_B).forEach { cid ->
                            favs += F.countFor(cid)
                            runCatching { B.clearByConv(cid) }
                            C.delete(cid); conv++
                        }
                        out.put("deletedConvs", conv); out.put("deletedFavs", favs)
                        out.put("branchRowsLeft", B.count())
                        out.put("testConvsLeft", C.idsByTitlePrefix(TITLE_MARK_B).size)
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "BRANCH ⇒ $text")
            runCatching { File(app.filesDir, "last-branch.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r234（乙-45 · A5）：**技能库**自检钩子（真机验收用）。
     *
     *   # 现状
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_SKILL --es do status
     *   # 种两条演示技能 ⇒ 返回 ids
     *   ... -a top.nephari.TEST_SKILL --es do seed
     *   # 新建一条（--es name/icon/desc/body/extra）
     *   ... -a top.nephari.TEST_SKILL --es do new --es name X --es body "..."
     *   # 编辑 / 复制 / 删除 / 上移 / 下移
     *   ... -a top.nephari.TEST_SKILL --es do edit  --el id <id> --es name X [--es body ...]
     *   ... -a top.nephari.TEST_SKILL --es do dup   --el id <id>
     *   ... -a top.nephari.TEST_SKILL --es do del   --el id <id>
     *   ... -a top.nephari.TEST_SKILL --es do up|down --el id <id>
     *   # 列表（含名称/图标/描述/正文/附加/排序位）
     *   ... -a top.nephari.TEST_SKILL --es do list
     *   # 一键套用（返回**应插进输入框的文本**）
     *   ... -a top.nephari.TEST_SKILL --es do apply --el id <id>
     *   # 新开一个库实例重读（证数据在盘）
     *   ... -a top.nephari.TEST_SKILL --es do reopen
     *   # 备份往返（导出→改库→全量还原→比对）
     *   ... -a top.nephari.TEST_SKILL --es do backup-rt
     *   # 清理（删名含标记的技能）
     *   ... -a top.nephari.TEST_SKILL --es do cleanup
     *
     * 结果 → <filesDir>/last-skill.json（另打 log tag=NephosTest）
     */
    private fun runSkill(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.data.PersonaStore.init(app) }
            top.nephari.data.SkillRepo.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            val S = top.nephari.data.SkillRepo
            try {
                when (what) {
                    "status" -> {
                        out.put("skills", S.count())
                        out.put("dbVersion", top.nephari.data.NephariDb.VERSION)
                        val a = org.json.JSONArray()
                        S.list().filter { it.name.contains(MARK_S) }.forEach { s ->
                            a.put(org.json.JSONObject().put("id", s.id).put("name", s.name).put("sort", s.sortIndex))
                        }
                        out.put("testSkills", a)
                    }
                    "seed" -> {
                        val i1 = S.create(
                            "$MARK_S·翻译成英文", icon = "🌐", description = "把下面这段话翻译成英文",
                            body = "请把下面这段话翻译成英文，保持语气：\n", extra = "{{正文粘贴在这里}}",
                        )
                        val i2 = S.create(
                            "$MARK_S·总结要点", icon = "📌", description = "三句话总结",
                            body = "用三句话总结下面的内容，每句不超过 20 字。",
                        )
                        val i3 = S.create(
                            "$MARK_S·代码审查", icon = "🔍", description = "审代码",
                            body = "请审查这段代码，按「问题/建议/风险」三栏给出。", extra = "语言=Kotlin",
                        )
                        out.put("ids", org.json.JSONArray().put(i1).put(i2).put(i3))
                        out.put("count", S.count())
                    }
                    "new" -> {
                        val id = S.create(
                            name = intent.getStringExtra("name") ?: (MARK_S + "·新技能"),
                            icon = intent.getStringExtra("icon") ?: "⚡",
                            description = intent.getStringExtra("desc") ?: "",
                            body = intent.getStringExtra("body") ?: "（正文）",
                            extra = intent.getStringExtra("extra") ?: "",
                        )
                        out.put("id", id); out.put("count", S.count())
                    }
                    "edit" -> {
                        val id = intent.getLongExtra("id", 0L)
                        val cur = S.get(id)
                        if (cur == null) { out.put("ok", false); out.put("error", "找不到 id=$id") } else {
                            val rows = S.update(
                                id,
                                name = intent.getStringExtra("name") ?: cur.name,
                                icon = intent.getStringExtra("icon") ?: cur.icon,
                                description = intent.getStringExtra("desc") ?: cur.description,
                                body = intent.getStringExtra("body") ?: cur.body,
                                extra = intent.getStringExtra("extra") ?: cur.extra,
                            )
                            out.put("ok", true); out.put("rows", rows)
                            S.get(id)?.let { out.put("name", it.name); out.put("body", it.body); out.put("extra", it.extra) }
                        }
                    }
                    "dup" -> {
                        val nid = S.duplicate(intent.getLongExtra("id", 0L))
                        out.put("newId", nid); out.put("count", S.count())
                        S.get(nid)?.let { out.put("name", it.name) }
                    }
                    "del" -> {
                        val id = intent.getLongExtra("id", 0L)
                        out.put("deleted", S.delete(id)); out.put("count", S.count())
                    }
                    "up", "down" -> {
                        val id = intent.getLongExtra("id", 0L)
                        val moved = S.move(id, if (what == "up") -1 else +1)
                        out.put("moved", moved)
                        out.put("order", org.json.JSONArray().apply { S.list().forEach { put(it.name) } })
                    }
                    // ★ 网络诊断：直接打一个 URL，把 HTTP 码 / 异常类 / 消息原样报出来
                    "fetch" -> {
                        val u = intent.getStringExtra("url")?.trim().orEmpty()
                        out.put("url", u)
                        try {
                            val c = (java.net.URL(u).openConnection() as java.net.HttpURLConnection).apply {
                                connectTimeout = 8000; readTimeout = 15000
                                setRequestProperty("User-Agent", "Nephari/diag (Android)")
                            }
                            val code = c.responseCode
                            val len = runCatching { c.inputStream.readBytes().size }.getOrDefault(-1)
                            out.put("code", code); out.put("bytes", len)
                            c.disconnect()
                        } catch (e: Exception) {
                            out.put("code", -1); out.put("error", e.javaClass.name + ": " + (e.message ?: ""))
                        }
                    }
                    "list" -> {
                        val a = org.json.JSONArray()
                        S.list().forEach { s ->
                            a.put(org.json.JSONObject().apply {
                                put("id", s.id); put("name", s.name); put("icon", s.icon)
                                put("desc", s.description); put("body", s.body); put("extra", s.extra)
                                put("sort", s.sortIndex); put("applyText", S.applyText(s))
                            })
                        }
                        out.put("count", a.length()); out.put("items", a)
                    }
                    "apply" -> {
                        val id = intent.getLongExtra("id", 0L)
                        val s = S.get(id)
                        if (s == null) { out.put("ok", false); out.put("error", "找不到 id=$id") } else {
                            out.put("ok", true); out.put("name", s.name)
                            out.put("inserted", S.applyText(s))
                        }
                    }
                    "reopen" -> {
                        val fresh = top.nephari.data.NephariDb(app).readableDatabase
                        val n = fresh.rawQuery("SELECT COUNT(*) FROM skills", null)
                            .use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        out.put("skillsFromFreshDb", n); out.put("skillsFromRepo", S.count())
                    }
                    "backup-rt" -> {
                        val before = S.count()
                        out.put("before", before)
                        val res = top.nephari.backup.BackupManager.exportNative(
                            app, top.nephari.backup.BackupManager.defaultOptions().copy(keys = false), pass = "", tag = "skillrt",
                        )
                        out.put("exported", res.ok); out.put("file", res.file); out.put("bytes", res.bytes)
                        if (!res.ok) { out.put("error", res.error) } else {
                            val bytes = java.io.File(top.nephari.backup.BackupManager.localDir(app), res.file).readBytes()
                            // 改动：加一条技能（标记）⇒ 计数应变 before+1
                            S.create("$MARK_S·往返", icon = "🧪", description = "rt", body = "往返", extra = "")
                            out.put("afterMutate", S.count())
                            val rep = top.nephari.backup.BackupManager.restore(
                                app, bytes, top.nephari.backup.BackupManager.Mode.FULL, "",
                            )
                            out.put("restoreOk", rep.ok); out.put("applied", rep.applied); out.put("restoreErr", rep.error)
                            out.put("afterRestore", S.count())
                            out.put("match", before == S.count())
                        }
                    }
                    "cleanup" -> {
                        out.put("deleted", S.clearByNameMarker(MARK_S))
                        out.put("skillsLeft", S.count())
                        // 备份往返残留的包也一并清（只留本 App 私有目录；不动 NAS）
                        runCatching {
                            top.nephari.backup.BackupManager.localDir(app)
                                .listFiles { f -> f.name.contains("skillrt") }
                                ?.forEach { it.delete() }
                        }
                    }
                    // ==================== ★★ r293（P1 · 技能目录版）====================
                    "fs" -> {
                        out.put("root", top.nephari.data.SkillFs.root(app).absolutePath)
                        out.put("diskDirs", org.json.JSONArray(top.nephari.data.SkillFs.skillDirs(app)))
                        val a = org.json.JSONArray()
                        S.list().forEach { s ->
                            val dir = if (s.dirName.isBlank()) null else top.nephari.data.SkillFs.dirOf(app, s.dirName)
                            a.put(org.json.JSONObject().apply {
                                put("id", s.id); put("name", s.name); put("dir", s.dirName)
                                put("mdExists", dir != null && java.io.File(dir, "SKILL.md").exists())
                                put("mdRaw", dir?.let { java.io.File(it, "SKILL.md").let { f -> if (f.exists()) f.readText().take(300) else "" } } ?: "")
                            })
                        }
                        out.put("rows", a)
                    }
                    "enable", "disable" -> {
                        val pid = runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L)
                        val dir = intent.getStringExtra("dir")?.trim().orEmpty()
                        val dn = dir.ifBlank {
                            val nm = intent.getStringExtra("name")?.trim().orEmpty()
                            S.list().firstOrNull { it.name == nm }?.dirName.orEmpty()
                        }
                        if (dn.isBlank()) { out.put("ok", false); out.put("error", "找不到 dir（要给的技能不在）") }
                        else {
                            S.setEnabled(pid, dn, what == "enable")
                            out.put("ok", true); out.put("persona", pid); out.put("dir", dn)
                            out.put("enabled", org.json.JSONArray(top.nephari.data.PersonaStore.enabledSkillDirs(pid)))
                        }
                    }
                    "avail" -> {
                        val pid = runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L)
                        out.put("persona", pid)
                        out.put("enabledDirs", org.json.JSONArray(top.nephari.data.PersonaStore.enabledSkillDirs(pid)))
                        val av = top.nephari.tools.SkillUse.available()
                        out.put("available", org.json.JSONArray(av.map { it.name }))
                        out.put("systemBlock", top.nephari.tools.SkillUse.systemBlock())
                        out.put("declared", top.nephari.tools.SkillUse.declare() != null)
                    }
                    "use" -> {
                        val nm = intent.getStringExtra("name")?.trim().orEmpty()
                        val path = intent.getStringExtra("path")?.trim().orEmpty()
                        val args = org.json.JSONObject().put("name", nm).apply { if (path.isNotBlank()) put("path", path) }.toString()
                        out.put("name", nm); out.put("path", path)
                        out.put("result", top.nephari.tools.SkillUse.run(args))
                    }
                    "importzip" -> {
                        val p = intent.getStringExtra("path")?.trim().orEmpty()
                        val f = java.io.File(p)
                        if (!f.exists()) { out.put("ok", false); out.put("error", "文件不在：$p") } else {
                            when (val r = top.nephari.data.SkillFs.importZip(app, f.readBytes())) {
                                is top.nephari.data.SkillFs.ImportResult.Ok -> { out.put("ok", true); out.put("names", org.json.JSONArray(r.names)) }
                                is top.nephari.data.SkillFs.ImportResult.Partial -> { out.put("ok", true); out.put("partial", true); out.put("names", org.json.JSONArray(r.names)); out.put("skipped", org.json.JSONArray(r.skipped)) }
                                is top.nephari.data.SkillFs.ImportResult.Fail -> { out.put("ok", false); out.put("rejected", true); out.put("reason", r.reason) }
                            }
                        }
                    }
                    "importlink" -> {
                        val u = intent.getStringExtra("url")?.trim().orEmpty()
                        when (val r = top.nephari.data.SkillFs.importLink(app, u)) {
                            is top.nephari.data.SkillFs.ImportResult.Ok -> { out.put("ok", true); out.put("names", org.json.JSONArray(r.names)) }
                            is top.nephari.data.SkillFs.ImportResult.Partial -> { out.put("ok", true); out.put("partial", true); out.put("names", org.json.JSONArray(r.names)); out.put("skipped", org.json.JSONArray(r.skipped)) }
                            is top.nephari.data.SkillFs.ImportResult.Fail -> { out.put("ok", false); out.put("rejected", true); out.put("reason", r.reason) }
                        }
                    }
                    "orphan" -> {
                        // 造一个技能 ⇒ 直接删它的磁盘目录（模拟外部删除）⇒ 看启用从各人格列表里剔掉
                        val pid = runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L)
                        val id = S.create("$MARK_S·孤儿", description = "orphan test", body = "孤儿测试正文")
                        val s = S.get(id)
                        val dn = s?.dirName ?: ""
                        S.setEnabled(pid, dn, true)
                        val enabledBefore = top.nephari.data.PersonaStore.enabledSkillDirs(pid)
                        // 外部删除：删目录（不删表）
                        top.nephari.data.SkillFs.deleteSkillDir(app, dn)
                        val removed = S.pruneOrphans()
                        out.put("dir", dn)
                        out.put("enabledBefore", org.json.JSONArray(enabledBefore))
                        out.put("removed", org.json.JSONArray(removed))
                        out.put("enabledAfter", org.json.JSONArray(top.nephari.data.PersonaStore.enabledSkillDirs(pid)))
                        out.put("rowGone", S.list().none { it.dirName == dn })
                        out.put("ghostRemoved", dn !in top.nephari.data.PersonaStore.enabledSkillDirs(pid))
                    }
                    "migrate" -> {
                        val before = org.json.JSONArray(S.list().map { it.name })
                        S.migrate()
                        out.put("beforeNames", before)
                        out.put("diskDirs", org.json.JSONArray(top.nephari.data.SkillFs.skillDirs(app)))
                        val a = org.json.JSONArray()
                        S.list().forEach { s -> a.put(org.json.JSONObject().put("name", s.name).put("dir", s.dirName).put("body", s.body.take(60))) }
                        out.put("after", a)
                    }
                    "legacy" -> {
                        // 模拟 r293 之前的「单条提示词」老行（dir_name 空、磁盘没有目录）⇒ 看是否**原地升级**成只有正文的 SKILL.md
                        val db = top.nephari.data.NephariDb(app).writableDatabase
                        val now = System.currentTimeMillis()
                        val bodyOld = "老技能正文：把下面内容三句话总结。"
                        val id = db.insert("skills", null, android.content.ContentValues().apply {
                            put("name", "$MARK_S·老技能"); put("icon", "🕰"); put("description", "老数据兼容")
                            put("body", bodyOld); put("extra", "附加=1"); put("sort_index", 999)
                            put("dir_name", ""); put("created_at", now); put("updated_at", now)
                        })
                        out.put("insertedId", id)
                        out.put("bodyBefore", bodyOld)
                        out.put("extraBefore", "附加=1")
                        S.migrate()
                        val dn = db.rawQuery("SELECT dir_name FROM skills WHERE id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) it.getString(0) ?: "" else "" }
                        out.put("dirName", dn)
                        val dir = top.nephari.data.SkillFs.dirOf(app, dn)
                        out.put("mdExists", dir != null && java.io.File(dir, "SKILL.md").exists())
                        out.put("mdRaw", dir?.let { f -> java.io.File(f, "SKILL.md").let { if (it.exists()) it.readText() else "" } } ?: "")
                        out.put("bodyAfter", S.get(id)?.body ?: "")
                        out.put("extraAfter", S.get(id)?.extra ?: "")
                        out.put("bodyUnchanged", (S.get(id)?.body ?: "") == bodyOld)
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "SKILL ⇒ $text")
            runCatching { File(app.filesDir, "last-skill.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r293（P2）：位置卡片兑底自检 —— ✗ 不依赖定位权限也能出卡片。
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_LOCCARD --es do manual --es addr "北京市朝阳区"
     *   ... --es do map --es lat 34.62 --es lon 112.45
     *   ... --es do auto
     *   ... --es do perm            # 看定位权限授权状态（兑底路不应需要它）
     */
    private fun runLocCard(app: Context, intent: Intent) {
        Thread {
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "perm" }
            out.put("do", what)
            try {
                when (what) {
                    "perm" -> {
                        val coarse = app.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
                        out.put("coarseLocationGranted", coarse)
                    }
                    "manual" -> {
                        val addr = intent.getStringExtra("addr")?.trim().orEmpty()
                        val (card, err) = top.nephari.tools.LocationOnce.manualByAddress(app, addr)
                        out.put("addr", addr); out.put("error", err)
                        if (card != null) {
                            out.put("title", card.title); out.put("subtitle", card.subtitle)
                            out.put("givesModel", card.modelText()); out.put("mapUri", card.mapUri())
                            out.put("hasCoords", card.hasCoords)
                        }
                    }
                    "map" -> {
                        val lat = intent.getStringExtra("lat")?.toDoubleOrNull() ?: 34.62
                        val lon = intent.getStringExtra("lon")?.toDoubleOrNull() ?: 112.45
                        val (card, err) = top.nephari.tools.LocationOnce.fromLatLon(app, lat, lon)
                        out.put("lat", lat); out.put("lon", lon); out.put("error", err)
                        if (card != null) {
                            out.put("title", card.title); out.put("subtitle", card.subtitle)
                            out.put("givesModel", card.modelText()); out.put("mapUri", card.mapUri())
                        }
                    }
                    "auto" -> {
                        val (card, err) = top.nephari.tools.LocationOnce.takeCard(app)
                        out.put("error", err)
                        if (card != null) { out.put("title", card.title); out.put("givesModel", card.modelText()) }
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "LOCCARD ⇒ $text")
            runCatching { File(app.filesDir, "last-loccard.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r236（乙-47）：MCP 服务器自检钩子。
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_MCP --es do status
     *   ... --es do add --es name "MCP验收·本地" --es url "http://192.0.2.10:8765/mcp" [--es auth bearer --es token xxx --es hdr X-API-Key]
     *   ... --es do connect --ei id <id>                 # initialize + tools/list ⇒ 列工具
     *   ... --es do connfail --es url "http://127.0.0.1:1/mcp"   # 必然连不上 ⇒ 看失败原因
     *   ... --es do list
     *   ... --es do call --ei id <id> --es tool <name> [--es args "{...}"]   # 真调一次工具
     *   ... --es do export | backup-rt | token | reopen | cleanup
     * 结果 → files/last-mcp.json ＋ log tag=NephosTest
     */
    private fun runMcp(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.data.PersonaStore.init(app) }
            top.nephari.data.McpRepo.init(app)
            top.nephari.security.SecretStore.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            val M = top.nephari.data.McpRepo
            fun serverBrief(s: top.nephari.data.McpRepo.Server) = org.json.JSONObject().apply {
                put("id", s.id); put("name", s.name); put("url", s.url)
                put("authKind", s.authKind); put("authHeader", s.authHeader)
                put("enabled", s.enabled); put("status", s.status); put("statusDetail", s.statusDetail)
                put("hasToken", M.hasToken(s.id))
                put("tools", org.json.JSONArray().apply { s.tools().forEach { t -> put(t.name) } })
            }
            try {
                when (what) {
                    "status" -> {
                        out.put("count", M.count()); out.put("enabled", M.enabledCount())
                        out.put("dbVersion", top.nephari.data.NephariDb.VERSION)
                        out.put("keystoreAvailable", top.nephari.security.SecretStore.available())
                        out.put("mcpToolNames", org.json.JSONArray().apply {
                            top.nephari.tools.McpTools.names().sorted().forEach { put(it) }
                        })
                        out.put("testServers", org.json.JSONArray().apply {
                            M.list().filter { it.name.contains(MARK_M) }.forEach { put(serverBrief(it)) }
                        })
                    }
                    "add" -> {
                        val id = M.create(
                            name = intent.getStringExtra("name") ?: (MARK_M + "·服务器"),
                            url = intent.getStringExtra("url") ?: "",
                            authKind = intent.getStringExtra("auth") ?: M.AUTH_NONE,
                            authHeader = intent.getStringExtra("hdr") ?: "",
                            note = intent.getStringExtra("note") ?: "",
                            enabled = intent.getBooleanExtra("enabled", true),
                            token = intent.getStringExtra("token") ?: "",
                        )
                        out.put("id", id); out.put("count", M.count())
                        M.get(id)?.let { out.put("server", serverBrief(it)) }
                    }
                    "connect" -> {
                        val id = intent.getLongExtra("id", 0L).let { if (it > 0) it else M.list().firstOrNull { s -> s.name.contains(MARK_M) }?.id ?: 0L }
                        val s = top.nephari.tools.McpTools.connect(id)
                        if (s != null) {
                            out.put("ok", true)
                            out.put("server", serverBrief(s))
                            out.put("exposedExample", org.json.JSONArray().apply {
                                s.tools().take(5).forEach { put(M.exposedName(s.id, it.name)) }
                            })
                        } else {
                            out.put("ok", false)
                            M.get(id)?.let { out.put("status", it.status); out.put("statusDetail", it.statusDetail) }
                        }
                    }
                    "connfail" -> {
                        val id = M.create(
                            name = MARK_M + "·连不上",
                            url = intent.getStringExtra("url") ?: "http://127.0.0.1:1/mcp",
                            note = "故意连不上（验收失败态）",
                        )
                        val s = top.nephari.tools.McpTools.connect(id)
                        out.put("id", id); out.put("connected", s != null)
                        M.get(id)?.let { out.put("status", it.status); out.put("statusDetail", it.statusDetail) }
                    }
                    "list" -> {
                        out.put("servers", org.json.JSONArray().apply { M.list().forEach { put(serverBrief(it)) } })
                        out.put("exposed", org.json.JSONArray().apply {
                            M.enabledTools().forEach { (_, t, ex) -> put(org.json.JSONObject().put("exposed", ex).put("orig", t.name)) }
                        })
                    }
                    "call" -> {
                        val id = intent.getLongExtra("id", 0L).let { if (it > 0) it else M.list().firstOrNull { s -> s.name.contains(MARK_M) }?.id ?: 0L }
                        val tool = intent.getStringExtra("tool") ?: ""
                        val args = intent.getStringExtra("args") ?: "{}"
                        val exposed = if (tool.startsWith("mcp__")) tool else M.exposedName(id, tool)
                        out.put("exposed", exposed)
                        // ★ 走【模型看到的那条工具派发】（ToolRegistry.runTool）—— ✗ 不旁路
                        val caps = Executors.caps(app)
                        val text = top.nephari.tools.ToolRegistry.runTool(exposed, args, caps, 0L)
                        out.put("result", text.take(1500))
                    }
                    "export" -> {
                        val pass = intent.getStringExtra("pass") ?: "r236test"
                        val res = top.nephari.backup.BackupManager.exportNative(
                            app, top.nephari.backup.BackupManager.defaultOptions().copy(keys = true), pass = pass, tag = "mcprt",
                        )
                        out.put("exported", res.ok); out.put("file", res.file); out.put("bytes", res.bytes)
                        if (res.ok) {
                            val bytes = java.io.File(top.nephari.backup.BackupManager.localDir(app), res.file).readBytes()
                            val zis = java.util.zip.ZipInputStream(java.io.ByteArrayInputStream(bytes))
                            val dataJson = runCatching {
                                var t = ""
                                var e = zis.nextEntry
                                while (e != null) { if (e.name == "data.json") { t = zis.readBytes().toString(Charsets.UTF_8) }; e = zis.nextEntry }
                                t
                            }.getOrDefault("")
                            // ★ 包里 mcpServers 计数（★ 不应出现 token 明文）
                            val jo = runCatching { org.json.JSONObject(dataJson) }.getOrNull()
                            out.put("mcpCountInPkg", jo?.optJSONObject("counts")?.optInt("mcpServers") ?: -1)
                            out.put("hasKeysEnvelope", jo?.has("keys") == true)
                        }
                    }
                    "backup-rt" -> {
                        val before = M.count()
                        out.put("before", before)
                        val pass = intent.getStringExtra("pass") ?: "r236test"
                        val res = top.nephari.backup.BackupManager.exportNative(
                            app, top.nephari.backup.BackupManager.defaultOptions().copy(keys = true), pass = pass, tag = "mcprt",
                        )
                        out.put("exported", res.ok); out.put("file", res.file); out.put("bytes", res.bytes)
                        if (!res.ok) { out.put("error", res.error) } else {
                            val bytes = java.io.File(top.nephari.backup.BackupManager.localDir(app), res.file).readBytes()
                            M.create(MARK_M + "·往返", "http://127.0.0.1:1/x", note = "rt")
                            out.put("afterMutate", M.count())
                            val rep = top.nephari.backup.BackupManager.restore(app, bytes, top.nephari.backup.BackupManager.Mode.FULL, pass)
                            out.put("restoreOk", rep.ok); out.put("applied", rep.applied); out.put("restoreErr", rep.error)
                            out.put("afterRestore", M.count()); out.put("match", before == M.count())
                        }
                    }
                    "token" -> {
                        // ★ 判据⑤：token 不以明文落盘 —— dump 保险柜 sp 文件，看能不能找到明文
                        val id = intent.getLongExtra("id", 0L).let { if (it > 0) it else M.list().firstOrNull { s -> s.name.contains(MARK_M) }?.id ?: 0L }
                        val probe = intent.getStringExtra("probe") ?: "NEPHARI-DUMMY-TOKEN-9f3a"
                        // 确保有一个带该 token 的服务器（没有就临时建一个）
                        val sid = if (M.hasToken(id)) id else {
                            val nid = M.create(MARK_M + "·token", "http://127.0.0.1:1/t", token = probe)
                            nid
                        }
                        if (!M.hasToken(sid)) M.create(MARK_M + "·token2", "http://127.0.0.1:1/t", token = probe)
                        val vf = java.io.File(app.filesDir.parentFile, "shared_prefs/nephari_secrets.xml")
                        val raw = if (vf.exists()) vf.readText() else ""
                        out.put("vaultFile", vf.absolutePath)
                        out.put("vaultExists", vf.exists())
                        out.put("plaintextPresent", raw.contains(probe))     // ★ 期望 false
                        out.put("encPrefixPresent", raw.contains("enc:v1:"))  // ★ 期望 true
                        out.put("hasToken", M.hasToken(sid))
                        out.put("tokenKey", M.tokenKey(sid))
                    }
                    "reopen" -> {
                        val fresh = top.nephari.data.NephariDb(app).readableDatabase
                        val n = fresh.rawQuery("SELECT COUNT(*) FROM mcp_servers", null)
                            .use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        out.put("serversFromFreshDb", n); out.put("serversFromRepo", M.count())
                    }
                    "cleanup" -> {
                        out.put("deleted", M.clearByNameMarker(MARK_M))
                        // ★ 顺带清「孤儿 token」：保险柜里 mcp_token_* 但服务器已不在（早期 id 漂移遗留）
                        val live = M.list().map { M.tokenKey(it.id) }.toSet()
                        val orphans = top.nephari.security.SecretStore.names().filter { it.startsWith("mcp_token_") && it !in live }
                        orphans.forEach { top.nephari.security.SecretStore.remove(it) }
                        out.put("orphanTokensCleared", org.json.JSONArray().apply { orphans.forEach { put(it) } })
                        out.put("serversLeft", M.count())
                        runCatching {
                            top.nephari.backup.BackupManager.localDir(app)
                                .listFiles { f -> f.name.contains("mcprt") }
                                ?.forEach { it.delete() }
                        }
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "MCP ⇒ $text")
            runCatching { File(app.filesDir, "last-mcp.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r237（乙-48 · A6）：**世界书**验收钩子 → `files/last-worldinfo.json`
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_WORLDINFO --es do status
     *   ... --es do seed                                            # 建一本带若干条目的世界书（供 ①/②/③/⑥）
     *   ... --es do trigger --es ctx "晚上抬头看天空"               # 触发诊断（逐条报命中；②未命中）
     *   ... --es do inject  --es ctx "..."                           # 直接算注入（前/后两段 ＋ 记账）
     *   ... --es do engine  --el conv N --es text "..."             # ★ 走引擎真路径 apiView ⇒ 回吐 system 原文（判据①）
     *   ... --es do mount   --es personas "1,2" --es convs "3" --ei id N
     *   ... --es do export-st --ei id N
     *   ... --es do roundtrip --ei id N                             # ST 导出→导入往返（中文不乱码）
     *   ... --es do reopen | backup-rt | cleanup
     */
    private fun runWorldInfo(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.data.PersonaStore.init(app) }
            runCatching { top.nephari.data.ConversationRepo.init(app) }
            top.nephari.data.WorldInfoRepo.init(app)
            // ★ engine 判据需要（记忆块/用量/引擎上下文）—— 与 MainActivity 同一套 init（幂等）
            top.nephari.memory.MemoryStore.init(app)
            top.nephari.data.UsageStore.init(app)
            top.nephari.engine.AgentEngine.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            val W = top.nephari.data.WorldInfoRepo
            // ★ 兼容 --ei（Int）/ --el（Long）两种传 id 的写法
            fun idOf(): Long = intent.getLongExtra("id", 0L).let { if (it > 0) it else intent.getIntExtra("id", 0).toLong() }
            fun ctxOf(): List<Pair<String, String>> =
                (intent.getStringExtra("ctx") ?: "").split('\n').filter { it.isNotBlank() }.map { "user" to it }
            fun entryBrief(e: top.nephari.data.WorldInfoRepo.Entry) = org.json.JSONObject().apply {
                put("id", e.id); put("name", e.name); put("keywords", org.json.JSONArray(e.keywords))
                put("secondary", org.json.JSONArray(e.secondaryKeywords)); put("position", e.position)
                put("priority", e.priority); put("enabled", e.enabled); put("useRegex", e.useRegex)
                put("caseSensitive", e.caseSensitive); put("scanDepth", e.scanDepth); put("constantActive", e.constantActive)
                put("chars", e.content.length)
            }
            fun testBooks() = W.books().filter { it.name.contains(MARK_W) }
            try {
                when (what) {
                    "status" -> {
                        out.put("dbVersion", top.nephari.data.NephariDb.VERSION)
                        out.put("books", W.bookCount()); out.put("line", W.line())
                        out.put("testBooks", org.json.JSONArray().apply {
                            testBooks().forEach { b ->
                                put(org.json.JSONObject().apply {
                                    put("id", b.id); put("name", b.name); put("enabled", b.enabled)
                                    put("mountGlobal", b.mountGlobal)
                                    put("mountPersonas", org.json.JSONArray(b.mountPersonas))
                                    put("mountConvs", org.json.JSONArray(b.mountConvs))
                                    put("entries", org.json.JSONArray().apply { W.entries(b.id).forEach { put(entryBrief(it)) } })
                                })
                            }
                        })
                    }
                    "seed" -> {
                        val bid = W.createBook(MARK_W + "·标准", description = "验收样例（含命中/未命中/前后/正则/常驻）", enabled = true)
                        val e1 = W.createEntry(bid, "天空", listOf("天空", "云"), content = "天空是蓝色的，云的形状随季节而变。", position = W.POS_AFTER, priority = 100)
                        val e2 = W.createEntry(bid, "魔法（次关键词 AND）", listOf("魔法"), listOf("学院"), content = "魔法学院在北境，冬季闭院。", position = W.POS_BEFORE, priority = 200)
                        val e3 = W.createEntry(bid, "常驻", emptyList(), content = "这是一条常驻设定（无需命中）。", position = W.POS_AFTER, priority = 50, constantActive = true)
                        val e4 = W.createEntry(bid, "正则天气", listOf("天[气氣]" ), content = "正则命中：今天转凉。", position = W.POS_AFTER, priority = 80, useRegex = true)
                        val e5 = W.createEntry(bid, "不该命中", listOf("不存在的关键词XYZ"), content = "这条不应该被注入。", position = W.POS_AFTER, priority = 10)
                        out.put("bookId", bid); out.put("entryIds", org.json.JSONArray(listOf(e1, e2, e3, e4, e5)))
                        out.put("books", W.bookCount()); out.put("entries", W.entryCount(bid))
                        // ★ 第二本（供判据③「多本 ＋ 挂载切换」）：条目不同，拿它挂到人格/会话
                        val bid2 = W.createBook(MARK_W + "·副", description = "第二本（挂载切换用）", enabled = true)
                        W.createEntry(bid2, "北境", listOf("北境"), content = "北境常年积雪，商队绕行。", position = W.POS_AFTER, priority = 90)
                        out.put("bookId2", bid2); out.put("books2", W.bookCount())
                    }
                    "trigger" -> {
                        val pid = intent.getLongExtra("persona", 0L)
                        val conv = intent.getLongExtra("conv", 0L)
                        out.put("ctx", intent.getStringExtra("ctx") ?: "")
                        out.put("report", W.triggerReport(pid, conv, ctxOf()))
                    }
                    "inject" -> {
                        val pid = intent.getLongExtra("persona", 0L)
                        val conv = intent.getLongExtra("conv", 0L)
                        val inj = W.buildInjection(pid, conv, ctxOf())
                        out.put("hits", inj.hits.size); out.put("tokens", inj.tokens)
                        out.put("maxTokens", W.WORLD_MAX_TOKENS)
                        out.put("line", inj.line())
                        out.put("before", inj.before); out.put("after", inj.after)
                    }
                    "engine" -> {
                        val conv = intent.getLongExtra("conv", 0L)
                        val text = intent.getStringExtra("text") ?: ""
                        val sess = top.nephari.engine.AgentEngine.sessionForConv(conv)
                        val system = sess.previewContext(text)
                        out.put("contextLine", sess.contextLine())
                        out.put("worldText", sess.worldInfoText())
                        out.put("system", system)
                    }
                    "mount" -> {
                        val id = idOf().let { if (it > 0) it else testBooks().firstOrNull()?.id ?: 0L }
                        val b = W.book(id)
                        if (b == null) out.put("error", "没找到本 id=$id") else {
                            val ps = (intent.getStringExtra("personas") ?: "").split(',').mapNotNull { it.trim().toLongOrNull() }
                            val cs = (intent.getStringExtra("convs") ?: "").split(',').mapNotNull { it.trim().toLongOrNull() }
                            val g = intent.getBooleanExtra("global", false)
                            W.updateBook(b.id, b.name, b.description, b.enabled, g, ps, cs)
                            out.put("book", org.json.JSONObject().apply {
                                put("id", b.id); put("mountGlobal", g)
                                put("mountPersonas", org.json.JSONArray(ps)); put("mountConvs", org.json.JSONArray(cs))
                                put("mountLine", W.book(b.id)?.mountLine() ?: "")
                            })
                            // 选定 persona/conv 下生效的本（含其它非标记本，如实）
                            val p0 = ps.firstOrNull() ?: 0L
                            val c0 = cs.firstOrNull() ?: 0L
                            out.put("activeForP", org.json.JSONArray(W.activeBooks(p0, 0L).map { it.name }))
                            out.put("activeForC", org.json.JSONArray(W.activeBooks(0L, c0).map { it.name }))
                        }
                    }
                    "export-st" -> {
                        val b = W.book(idOf().let { if (it > 0) it else testBooks().firstOrNull()?.id ?: 0L })
                        if (b == null) out.put("error", "没找到本") else {
                            val json = W.exportSt(b)
                            out.put("bytes", json.toByteArray(Charsets.UTF_8).size)
                            out.put("st", json)
                        }
                    }
                    "roundtrip" -> {
                        val b = W.book(idOf().let { if (it > 0) it else testBooks().firstOrNull()?.id ?: 0L })
                        if (b == null) out.put("error", "没找到本") else {
                            val before = W.entries(b.id)
                            val st = W.exportSt(b)
                            val newId = W.importSt(st, b.name + "·往返")
                            val after = W.entries(newId)
                            out.put("exportedEntries", before.size); out.put("importedEntries", after.size)
                            out.put("bmNames", org.json.JSONArray(before.map { it.name }))
                            out.put("amNames", org.json.JSONArray(after.map { it.name }))
                            out.put("bmContent0", before.firstOrNull()?.content ?: "")
                            out.put("amContent0", after.getOrNull(before.indexOfFirst { it.name == "天空" }.coerceAtLeast(0))?.content ?: "")
                            // 逐字段对账（名称/内容/关键词/位置/优先级/启用）
                            val bm = java.util.TreeMap<String, top.nephari.data.WorldInfoRepo.Entry>(); before.forEach { bm[it.name] = it }
                            val am = java.util.TreeMap<String, top.nephari.data.WorldInfoRepo.Entry>(); after.forEach { am[it.name] = it }
                            val diffs = org.json.JSONArray()
                            bm.keys.forEach { k ->
                                val x = bm[k]!!; val y = am[k]
                                if (y == null) { diffs.put("缺：$k") } else {
                                    if (x.content != y.content) diffs.put("内容不一致：$k")
                                    if (x.keywords != y.keywords) diffs.put("主关键词不一致：$k")
                                    if (x.secondaryKeywords != y.secondaryKeywords) diffs.put("次关键词不一致：$k")
                                    if (x.position != y.position) diffs.put("位置不一致：$k")
                                    if (x.priority != y.priority) diffs.put("优先级不一致：$k（${x.priority} vs ${y.priority}）")
                                    if (x.enabled != y.enabled) diffs.put("启用不一致：$k")
                                    if (x.constantActive != y.constantActive) diffs.put("常驻不一致：$k")
                                    if (x.useRegex != y.useRegex) diffs.put("正则不一致：$k")
                                }
                            }
                            out.put("diffs", diffs); out.put("clean", diffs.length() == 0)
                            out.put("importedBookId", newId)
                        }
                    }
                    "reopen" -> {
                        val fresh = top.nephari.data.NephariDb(app).readableDatabase
                        val b = fresh.rawQuery("SELECT COUNT(*) FROM worldbooks", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        val e = fresh.rawQuery("SELECT COUNT(*) FROM world_entries", null).use { if (it.moveToFirst()) it.getInt(0) else -1 }
                        out.put("booksFromFreshDb", b); out.put("entriesFromFreshDb", e)
                        out.put("booksFromRepo", W.bookCount())
                    }
                    "backup-rt" -> {
                        val before = W.bookCount()
                        out.put("before", before)
                        val pass = intent.getStringExtra("pass") ?: "r237test"
                        val res = top.nephari.backup.BackupManager.exportNative(
                            app, top.nephari.backup.BackupManager.defaultOptions().copy(keys = true), pass = pass, tag = "worldrt",
                        )
                        out.put("exported", res.ok); out.put("file", res.file); out.put("bytes", res.bytes)
                        if (!res.ok) { out.put("error", res.error) } else {
                            val bytes = java.io.File(top.nephari.backup.BackupManager.localDir(app), res.file).readBytes()
                            val oldId = testBooks().firstOrNull()?.id ?: 0L
                            W.createBook(MARK_W + "·往返扰动", description = "rt")
                            out.put("afterMutate", W.bookCount())
                            val rep = top.nephari.backup.BackupManager.restore(app, bytes, top.nephari.backup.BackupManager.Mode.FULL, pass)
                            out.put("restoreOk", rep.ok); out.put("applied", rep.applied); out.put("restoreErr", rep.error)
                            out.put("afterRestore", W.bookCount()); out.put("match", before == W.bookCount())
                            // ★ 原 id 没漂（防漂移）：还原后旧 id 仍在，引用关系不断
                            out.put("origIdSurvives", if (oldId > 0) W.book(oldId) != null else true)
                        }
                    }
                    "cleanup" -> {
                        val (b, e) = W.clearByMarker(MARK_W + "·")
                        out.put("booksDeleted", b); out.put("entriesDeleted", e)
                        out.put("booksLeft", W.bookCount())
                        runCatching {
                            top.nephari.backup.BackupManager.localDir(app)
                                .listFiles { f -> f.name.contains("worldrt") }?.forEach { it.delete() }
                        }
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "WORLDINFO ⇒ $text")
            runCatching { File(app.filesDir, "last-worldinfo.json").writeText(text + "\n") }
        }.start()
    }

    /**
     * ★★ r238（乙-49 · A9）：**统一导航（NAV）**验收钩子 → `files/last-nav.json`
     *
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_NAV --es do status
     *   ... --es do open --es id skills        # 校验某 id 的映射目标路由（✗ 不改 UI）
     *   ... --es do setlast --es id mcp        # 写「上次停留」（判据⑤）
     *   ... --es do cleanup                    # 清 nav_last
     */
    private fun runNav(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            try {
                val N = top.nephari.ui.NavDrawer
                fun targetOf(id: String) = N.entries.firstOrNull { it.id == id }?.route ?: ""
                when (what) {
                    "status" -> {
                        out.put("count", N.entries.size)
                        out.put("last", N.last())
                        out.put("line", N.line())
                        out.put("entries", org.json.JSONArray().apply {
                            N.entries.forEach { e ->
                                put(org.json.JSONObject().apply {
                                    put("id", e.id); put("label", e.label)
                                    put("sub", e.sub); put("route", e.route)
                                })
                            }
                        })
                    }
                    "open" -> {
                        val id = intent.getStringExtra("id") ?: ""
                        val route = targetOf(id)
                        out.put("id", id); out.put("route", route); out.put("known", route.isNotBlank())
                    }
                    "setlast" -> {
                        val id = intent.getStringExtra("id") ?: ""
                        N.markLast(id); out.put("last", N.last()); out.put("route", targetOf(id))
                    }
                    "cleanup" -> { top.nephari.Prefs.navLast = ""; out.put("last", N.last()) }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val text = out.toString()
            Log.i(TAG, "NAV ⇒ $text")
            runCatching { File(app.filesDir, "last-nav.json").writeText(text + "\n") }
        }.start()
    }

    private fun runExport(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.data.PersonaStore.init(app) }
            top.nephari.data.ConversationRepo.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty()
            val dir = File(app.filesDir, "export-test").apply { mkdirs() }
            out.put("do", what)
            try {
                when (what) {
                    "status" -> {
                        out.put("module", "SessionExport " + top.nephari.export.SessionExport.VERSION)
                        out.put("formats", "md/txt/json + longimage")
                        out.put("my", "导出验收 会话数=" + top.nephari.data.ConversationRepo.idsByTitlePrefix("导出验收").size)
                    }
                    "seed" -> {
                        val turns = intent.getIntExtra("turns", 4).coerceIn(1, 400)
                        val id = seedExportConv(app, turns)
                        out.put("conv", id); out.put("turns", turns)
                        out.put("messages", top.nephari.data.ConversationRepo.messagesFull(id).size)
                        out.put("title", top.nephari.data.ConversationRepo.title(id))
                    }
                    "md", "txt", "json" -> {
                        val fmt = top.nephari.export.SessionExport.Fmt.valueOf(what.uppercase())
                        val id = pickExportConv(app, intent)
                        out.put("conv", id)
                        val text = top.nephari.export.SessionExport.renderText(app, id, fmt)
                        val f = File(dir, "conv$id-$what.${fmt.ext}")
                        f.writeText(text)
                        out.put("ok", true); out.put("file", f.name); out.put("bytes", f.length()); out.put("chars", text.length)
                        out.put("stats", top.nephari.export.SessionExport.stats(top.nephari.data.ConversationRepo.messagesFull(id)).line())
                        out.put("hasToolCall", text.contains("工具调用", true) || text.contains("tool_calls", true))
                        out.put("hasAttach", text.contains("附件", true) || text.contains("attachments", true))
                        out.put("head", text.take(600))
                    }
                    "image" -> {
                        val id = pickExportConv(app, intent)
                        out.put("conv", id)
                        val base = "conv$id-长图"
                        val names = org.json.JSONArray()
                        val res = top.nephari.export.LongImage.render(app, id) { idx, total, bmp ->
                            val nm = if (total == 1) "$base.png" else "$base-$idx.png"
                            val f = File(dir, nm)
                            java.io.FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                            names.put(nm); f.length().toInt()
                        }
                        out.put("ok", res.ok); out.put("image", res.line())
                        out.put("width", res.width); out.put("height", res.height); out.put("parts", res.parts)
                        out.put("scale", res.scale.toDouble()); out.put("chunks", res.chunks); out.put("ms", res.ms)
                        out.put("files", names)
                    }
                    "batch" -> {
                        val ids = listOf(seedExportConv(app, 3), seedExportConv(app, 5), seedExportConv(app, 8))
                        out.put("ids", org.json.JSONArray(ids))
                        val merged = top.nephari.export.SessionExport.renderBatch(app, ids, top.nephari.export.SessionExport.Fmt.MD, top.nephari.export.SessionExport.BatchMode.MERGED)
                        File(dir, "batch-merged.md").writeBytes(merged)
                        val zipped = top.nephari.export.SessionExport.renderBatch(app, ids, top.nephari.export.SessionExport.Fmt.MD, top.nephari.export.SessionExport.BatchMode.ZIP)
                        File(dir, "batch.zip").writeBytes(zipped)
                        out.put("mergedBytes", merged.size); out.put("zipBytes", zipped.size)
                        out.put("mergedHead", String(merged, Charsets.UTF_8).take(300))
                    }
                    "big" -> {
                        val turns = intent.getIntExtra("turns", 120).coerceIn(1, 600)
                        val chars = intent.getIntExtra("chars", 420).coerceIn(40, 5000)
                        val id = seedBigConv(app, turns, chars)
                        val msgs = top.nephari.data.ConversationRepo.messagesFull(id)
                        val stats = top.nephari.export.SessionExport.stats(msgs)
                        val pss0 = pssKb()
                        val tA = android.os.SystemClock.elapsedRealtime()
                        val mdText = top.nephari.export.SessionExport.renderText(app, id, top.nephari.export.SessionExport.Fmt.MD)
                        val tMd = android.os.SystemClock.elapsedRealtime() - tA
                        val tJ = android.os.SystemClock.elapsedRealtime()
                        val jsText = top.nephari.export.SessionExport.renderText(app, id, top.nephari.export.SessionExport.Fmt.JSON)
                        val tJson = android.os.SystemClock.elapsedRealtime() - tJ
                        File(dir, "big.md").writeText(mdText)
                        File(dir, "big.json").writeText(jsText)
                        val tI = android.os.SystemClock.elapsedRealtime()
                        var imgBytes = 0L
                        val img = top.nephari.export.LongImage.render(app, id) { idx, total, bmp ->
                            val f = File(dir, if (total == 1) "big.png" else "big-$idx.png")
                            java.io.FileOutputStream(f).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                            imgBytes += f.length(); f.length().toInt()
                        }
                        val tImg = android.os.SystemClock.elapsedRealtime() - tI
                        val pss1 = pssKb()
                        out.put("conv", id); out.put("turns", turns)
                        out.put("stats", stats.line())
                        out.put("mdMs", tMd); out.put("jsonMs", tJson); out.put("pngMs", tImg)
                        out.put("mdBytes", mdText.length); out.put("jsonBytes", jsText.length)
                        out.put("image", img.line()); out.put("imgParts", img.parts); out.put("imgBytes", imgBytes)
                        out.put("pssBeforeKb", pss0); out.put("pssAfterKb", pss1); out.put("pssDeltaKb", pss1 - pss0)
                        out.put("ok", img.ok)
                    }
                    "cleanup" -> {
                        var n = 0
                        for (cn in top.nephari.data.ConversationRepo.idsByTitlePrefix("导出验收")) { top.nephari.data.ConversationRepo.delete(cn); n++ }
                        for (cn in top.nephari.data.ConversationRepo.idsByTitlePrefix("导出压测")) { top.nephari.data.ConversationRepo.delete(cn); n++ }
                        runCatching { dir.deleteRecursively() }
                        out.put("deletedConversations", n)
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val s = out.toString()
            Log.i(TAG, "EXPORT[$what] ⇒ $s")
            runCatching { File(app.filesDir, "last-export.json").writeText(s + "\n") }
        }.start()
    }

    /** 演示会话：turns 轮（user + assistant + tool 结果），带一个真附件 + 一个缺失附件 */
    private fun seedExportConv(app: Context, turns: Int): Long {
        val R = top.nephari.data.ConversationRepo
        val n = R.idsByTitlePrefix("导出验收").size + 1
        val id = R.newConversation("导出验收·r229·$n")
        val upload = File(File(app.filesDir, "rikka"), "upload").apply { mkdirs() }
        runCatching { File(upload, "r229-attach.txt").writeText("附件内容示例 r229\n") }
        for (i in 1..turns) {
            R.append(id, top.nephari.engine.ChatMsg(role = "user", content = "第 $i 轮：用户提问，用来验证导出的轮次与正文。"))
            R.append(
                id,
                top.nephari.engine.ChatMsg(
                    role = "assistant",
                    content = "第 $i 轮的回答：" + "内容段落 ".repeat(6),
                    toolCalls = if (i == 1) listOf(top.nephari.engine.ToolCall("call-$i", "exec", "{\"cmd\":\"echo hi\"}")) else emptyList(),
                    toolCallId = if (i == 1) "call-$i" else null,
                ),
            )
            R.appendTool(id, "exec", "echo r229-$i", "r229-$i\n", "{\"exit\":0,\"ms\":5,\"timeout\":false}", "call-$i")
        }
        // 附件占位（一条真附件 + 一个缺失——验证“如实：不丢也不谎报在盘”）
        val seq = (R.messagesFull(id).maxOfOrNull { it.seq } ?: 0L) + 1
        R.importMessage(
            convId = id, seq = seq, role = "user", content = "看一下这两个附件（一个在盘、一个不在）。",
            attachmentsJson = org.json.JSONArray(listOf("r229-attach.txt", "missing-r229.png")).toString(),
            createdAt = System.currentTimeMillis(),
        )
        return id
    }

    /** 压测会话：turns 轮，每段约 chars 字（默认 ~>10 万字 / 240 条消息） */
    private fun seedBigConv(app: Context, turns: Int, chars: Int): Long {
        val R = top.nephari.data.ConversationRepo
        val id = R.newConversation("导出压测·r229")
        val body = "这是一段用于压测长图与导出的文本。".repeat((chars / 16).coerceAtLeast(1))
        for (i in 1..turns) {
            R.append(id, top.nephari.engine.ChatMsg(role = "user", content = "压测问题 $i：$body"))
            R.append(id, top.nephari.engine.ChatMsg(role = "assistant", content = "压测回答 $i：$body"))
        }
        return id
    }

    private fun pickExportConv(app: Context, intent: Intent): Long {
        val given = intent.getLongExtra("conv", 0L)
        if (given > 0) return given
        return top.nephari.data.ConversationRepo.idsByTitlePrefix("导出验收").firstOrNull()
            ?: seedExportConv(app, 4)
    }

    /**
     * ★★ r240（乙-51 · A12）：**思考段 / 附件 UI 展示**自检钩子
     *
     *   # 种一条「含思考段 + 附件」的会话（走真落库写入口）
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_THINKATTACH --es do seed
     *   # 流式驱动：往聊天页真渲染总线合成 thinking/reasoning/正文块（无需模型也能截图折叠区跟着出）
     *   ... --es do stream [--el conv <id>]
     *   # 回放：从库里读回 —— 核 reasoning / attachments 真在（杀进程重启后也走它）
     *   ... --es do reopen [--el conv <id>]
     *   # 导出：把种子会话导出，核导出口径里含思考段与附件
     *   ... --es do export [--el conv <id>]
     *   ... --es do cleanup
     *
     * 结果 → <filesDir>/last-thinkattach.json
     */
    private fun runThinkAttach(app: Context, intent: Intent) {
        Thread {
            top.nephari.Prefs.init(app)
            runCatching { top.nephari.data.PersonaStore.init(app) }
            top.nephari.data.ConversationRepo.init(app)
            val out = org.json.JSONObject()
            val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
            out.put("do", what)
            try {
                when (what) {
                    "status" -> {
                        out.put("convs", top.nephari.data.ConversationRepo.idsByTitlePrefix(MARK_T).size)
                        out.put("model", "ConversationRepo.messages 已带 reasoning / attachments 列")
                    }
                    "seed" -> {
                        val id = seedThinkConv(app)
                        out.put("conv", id)
                        out.put("title", top.nephari.data.ConversationRepo.title(id))
                        val msgs = top.nephari.data.ConversationRepo.messages(id)
                        out.put("messages", msgs.size)
                        out.put("withReasoning", msgs.count { !it.reasoning.isNullOrBlank() })
                        out.put("withAttach", msgs.count { !it.attachments.isNullOrBlank() })
                    }
                    "stream" -> {
                        val id = pickThinkConv(app, intent)
                        out.put("conv", id)
                        val B = top.nephari.ui.UiAnimBus
                        B.t0 = System.currentTimeMillis()
                        B.emit(top.nephari.engine.AgentEvent.Thinking(1))
                        val think = listOf("思考：先看用户给了什么 ", "→ 图要预览、文档交系统 ", "→ 不在盘的要如实标。")
                        for (p in think) { B.emit(top.nephari.engine.AgentEvent.ReasoningChunk(p)); Thread.sleep(200) }
                        val body = listOf("这是", "一条", "流式", "回答。")
                        for (p in body) { B.emit(top.nephari.engine.AgentEvent.AssistantChunk(p)); Thread.sleep(200) }
                        B.emit(
                            top.nephari.engine.AgentEvent.AssistantDone(
                                "这是一条流式回答。",
                                "思考：先看用户给了什么 → 图要预览、文档交系统 → 不在盘的要如实标。",
                            ),
                        )
                        Thread.sleep(700)
                        out.put("emitted", true)
                        out.put("note", "已把 thinking/reasoning/chunk/done 合成进 UiAnimBus ⇒ 聊天页（该会话）真渲染")
                    }
                    "reopen" -> {
                        val id = pickThinkConv(app, intent)
                        out.put("conv", id)
                        val msgs = top.nephari.data.ConversationRepo.messages(id)
                        out.put("messages", msgs.size)
                        out.put("reasoningCount", msgs.count { !it.reasoning.isNullOrBlank() })
                        out.put("attachCount", msgs.count { !it.attachments.isNullOrBlank() })
                        out.put("reasoningPreview", msgs.firstOrNull { !it.reasoning.isNullOrBlank() }?.reasoning?.take(80))
                        out.put("attachPreview", msgs.firstOrNull { !it.attachments.isNullOrBlank() }?.attachments)
                    }
                    "export" -> {
                        val id = pickThinkConv(app, intent)
                        out.put("conv", id)
                        val dir = File(app.filesDir, "export-test").apply { mkdirs() }
                        val md = top.nephari.export.SessionExport.renderText(app, id, top.nephari.export.SessionExport.Fmt.MD)
                        File(dir, "conv$id-thinkattach.md").writeText(md)
                        val js = top.nephari.export.SessionExport.renderText(app, id, top.nephari.export.SessionExport.Fmt.JSON)
                        File(dir, "conv$id-thinkattach.json").writeText(js)
                        out.put("mdHasReasoning", md.contains("思考"))
                        out.put("mdHasAttach", md.contains("附件"))
                        out.put("jsonHasReasoning", js.contains("\"reasoning\""))
                        out.put("jsonHasAttachments", js.contains("\"attachments\""))
                        out.put("mdHead", md.take(500))
                    }
                    "cleanup" -> {
                        var n = 0
                        for (cn in top.nephari.data.ConversationRepo.idsByTitlePrefix(MARK_T)) {
                            top.nephari.data.ConversationRepo.delete(cn); n++
                            runCatching { File(app.filesDir, "att/conv$cn").deleteRecursively() }
                        }
                        runCatching { File(File(app.filesDir, "rikka"), "upload/r240-note.txt").delete() }
                        out.put("deletedConversations", n)
                    }
                    else -> out.put("error", "未知 do=$what")
                }
            } catch (e: Throwable) {
                out.put("error", e.javaClass.simpleName + ": " + e.message)
            }
            val s = out.toString()
            Log.i(TAG, "THINKATTACH[$what] ⇒ $s")
            runCatching { File(app.filesDir, "last-thinkattach.json").writeText(s + "\n") }
        }.start()
    }

    /** ★★ r240：造一条「含思考段 + 附件」的会话（真图 + 真文档 + 一个不在盘）—— 真落库写入口 */
    private fun seedThinkConv(app: Context): Long {
        val R = top.nephari.data.ConversationRepo
        val n = R.idsByTitlePrefix(MARK_T).size + 1
        val id = R.newConversation("$MARK_T·r240·$n")
        // 真附件①：一张小 PNG（放 files/att/conv<id>/）
        val attDir = File(app.filesDir, "att/conv$id").apply { mkdirs() }
        val pngName = "r240-preview.png"
        runCatching {
            val bmp = android.graphics.Bitmap.createBitmap(160, 100, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            c.drawColor(android.graphics.Color.parseColor("#3F7FE0"))
            c.drawText("r240", 46f, 60f, android.graphics.Paint().apply {
                color = android.graphics.Color.WHITE; textSize = 30f
            })
            java.io.FileOutputStream(File(attDir, pngName)).use {
                bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
            }
        }
        // 真附件②：一个 txt 文档（放 files/rikka/upload/）
        val upload = File(File(app.filesDir, "rikka"), "upload").apply { mkdirs() }
        val docName = "r240-note.txt"
        runCatching { File(upload, docName).writeText("附件示例（r240）\n思考段与附件的 UI 展示验收。\n") }
        R.importMessage(
            convId = id, seq = 1, role = "user",
            content = "看下这几个附件（一张图 + 一个文档 + 一个不在盘）。",
            attachmentsJson = org.json.JSONArray(listOf(pngName, docName, "missing-r240.png")).toString(),
            createdAt = System.currentTimeMillis(),
        )
        val think = "先看用户给了什么：\n" +
            "① 一张 PNG ⇒ 应当能点开预览；\n" +
            "② 一个 txt 文档 ⇒ 交给系统 App 打开；\n" +
            "③ missing-r240.png 不在盘 ⇒ 如实标「不在盘」，不谎报。\n" +
            "结论：按类型给图标、给名字、给大小。"
        R.importMessage(
            convId = id, seq = 2, role = "assistant",
            content = "收到三个附件：两个在盘（一张图、一个文档），一个不在盘。图片点开预览，文档交系统打开。",
            reasoning = think, createdAt = System.currentTimeMillis(),
        )
        return id
    }

    private fun pickThinkConv(app: Context, intent: Intent): Long {
        val want = intent.getLongExtra("conv", 0L)
        if (want > 0) return want
        return top.nephari.data.ConversationRepo.idsByTitlePrefix(MARK_T).lastOrNull() ?: seedThinkConv(app)
    }

    private fun pssKb(): Int = runCatching {
        val mi = android.os.Debug.MemoryInfo()
        android.os.Debug.getMemoryInfo(mi)
        mi.totalPss
    }.getOrDefault(0)

    companion object {
        /** ★ r84：bench 单飞锁（防重复投递把两轮叠在一起抢库） */
        private val benchBusy = java.util.concurrent.atomic.AtomicBoolean(false)
        const val ACTION_IGNITE = "top.nephari.TEST_IGNITE"
        const val ACTION_PROOT = "top.nephari.TEST_PROOT"
        const val ACTION_MEM = "top.nephari.TEST_MEM"
        const val ACTION_TOK = "top.nephari.TEST_TOK"
        const val ACTION_TOKFILE = "top.nephari.TEST_TOKFILE"
        const val ACTION_BENCH = "top.nephari.TEST_BENCH"
        const val ACTION_PREF = "top.nephari.TEST_PREF"
        // ★ r318：回复完成通知的自检入口（`--ei conv 1 --es title … --es text …`）
        const val ACTION_NOTIFY = "top.nephari.TEST_NOTIFY"
        // ★ r318：文档解析自检（`--es path /sdcard/a.docx`）
        const val ACTION_DOC = "top.nephari.TEST_DOC"
        // ★ r318：root 点火诊断（su 到底为什么 EACCES）
        const val ACTION_SU = "top.nephari.TEST_SU"
        // ★★ su-inside-poc（增量 PoC）：砍 HelperMain → 进程内直接 su 的完整验证入口
        const val ACTION_SU_POC = "top.nephari.TEST_SU_POC"
        // ★ 2026-09-26：adb 档「App 自己点火」（对比 r147 的「电脑侧 adb 手动起」）
        const val ACTION_ADB_WIRED = "top.nephari.TEST_ADB_WIRED"
        const val ACTION_ADB_WIRELESS = "top.nephari.TEST_ADB_WIRELESS"
        const val ACTION_ADB_AUTO = "top.nephari.TEST_ADB_AUTO"
        // ★ 2026-09-26（本轮）：「先探测，在就不点火」验收三件套
        const val ACTION_ADB_ENSURE = "top.nephari.TEST_ADB_ENSURE"
        const val ACTION_ADB_STATUS = "top.nephari.TEST_ADB_STATUS"
        const val ACTION_ADB_SELFTEST = "top.nephari.TEST_ADB_SELFTEST"
        // ★ 2026-09-26：导出 App 自持 adb 公钥（→ filesDir/adb.pubkey），给 root 助手写 adb_keys 用
        const val ACTION_ADB_PUBKEY = "top.nephari.TEST_ADB_PUBKEY"

        // ★★ 两条链的测试钩子（作者 20:41 item 2）—— ★ **不绕四闸/白名单/许可** ✗，只是“喂输入”
        const val ACTION_TEST_HOST = "top.nephari.TEST_HOST"       // → 宿主动作链 → files/last-host.json
        const val ACTION_TEST_SANDBOX = "top.nephari.TEST_SANDBOX" // → 沙盒链   → files/last-sandbox.json
        const val ACTION_SBDNS = "top.nephari.TEST_SBDNS"           // ★★ 乙-21（r212）：沙盒 DNS / 网络就绪自检 → files/last-sbdns.json

        // ★★ 两域分家（2026-09-26）：直接走【模型看到的那条工具派发】验收跨域引导
        const val ACTION_TOOL = "top.nephari.TEST_TOOL"

        // ★★ 四档权限（2026-09-26）：跑一次路由 / 取路由日志 / 开关档位（验收用）
        const val ACTION_TIERS = "top.nephari.TEST_TIERS"
        const val ACTION_TIERLOG = "top.nephari.TEST_TIERLOG"
        const val ACTION_TIERCFG = "top.nephari.TEST_TIERCFG"
        const val ACTION_VOICE = "top.nephari.TEST_VOICE"   // ★ r174：语音自检（asr/tts/acoustic/dump）
        const val ACTION_UI = "top.nephari.TEST_UI"         // ★ r175：ui 域 / 无障碍自检
        const val ACTION_PAIR = "top.nephari.TEST_PAIR"     // ★ r176：adb 无线配对（probe/discover/status/pair）
        const val ACTION_LOCAL = "top.nephari.TEST_LOCAL"   // ★ r179：本地工具（local 域）自检
        const val ACTION_JS = "top.nephari.TEST_JS"         // ★ r188：JS（local_js）自检
        const val ACTION_ALIGN = "top.nephari.TEST_ALIGN"   // ★ r191：helper 自动对齐（指纹比对 + 热重启）
        const val ACTION_TTS = "top.nephari.TEST_TTS"       // ★★ r198：多家 TTS（status/set/voices/probe/synth/play/reset）
        const val ACTION_PERM = "top.nephari.TEST_PERM"     // ★★ 乙-1：许可模型 ＋ 判口自检（三态/记忆/调用）
        const val ACTION_VM = "top.nephari.TEST_VOICEMODE" // ★★ 乙-10（r201）：语音会话自检（state/start/stop/pause/resume/interrupt/echo/nostub）
        const val ACTION_PERSONA = "top.nephari.TEST_PERSONA" // ★★ 乙-11（r202）：人格 / 工作区 / 记忆 scope（status/run/new/switch/ws/mem/cleanup）
        const val ACTION_MEMUI = "top.nephari.TEST_MEMUI"
        const val ACTION_MATHUI = "top.nephari.TEST_MATHUI"   // ★★ beta 0.3.0：公式渲染样例会话（seed/cleanup）
        const val ACTION_USAGE = "top.nephari.TEST_USAGE"     // ★★ beta 0.5.0：用量页自检（seed/cleanup）
        const val ACTION_WEBDAV = "top.nephari.TEST_WEBDAV"   // ★★ beta 0.3.x：WebDAV 备份出口自检（config/test/list/run/cleanup）
        const val ACTION_MEMHIDE = "top.nephari.TEST_MEMHIDE" // ★★ 乙-20（r211）：记忆「从我这里移除」（status/run/cleanup/seed）
        const val ACTION_BACKUP = "top.nephari.TEST_BACKUP"   // ★★ 乙-13（r204）：App 备份/还原 ＋ 酒馆卡兼容
        const val ACTION_NOTIF = "top.nephari.TEST_NOTIF"     // ★★ 乙-14（r205）：读通知 / 勿扰 自检（status/names/list/self/dnd/dndset/jump/caps/gate）
        const val ACTION_PROFILE = "top.nephari.TEST_PROFILE" // ★★ 乙-19（r210）：用户档案（全局一份）自检（status/run/set/get/clear/cleanup）
        const val ACTION_MEMDEC = "top.nephari.TEST_MEMDEC"   // ★★ 乙-15（r206）：B1 三决策 / top-k 降 / 单条定长（status/run/cleanup）
        const val ACTION_ROOTADMIN = "top.nephari.TEST_ROOTADMIN" // ★★ 乙-24（r215）：root 档闸④ appMainPid —— App 主进程直发一条 admin.*，留原文
        const val ACTION_UIPOLISH = "top.nephari.TEST_UIPOLISH"   // ★★ 乙-25（r216）：界面小步自检（seed/ask/cleanup）→ files/last-uipolish.json
        const val ACTION_ANIM = "top.nephari.TEST_ANIM"           // ★★ 乙-27（r218）：对话返回体验（stream/stage/tool/timing/off/cleanup）→ files/last-anim.json
        const val ACTION_THEME = "top.nephari.TEST_THEME"         // ★★ 乙-34（r224）：个性化主题（颜色/背景/不透明度/多套）→ files/last-theme.json
        const val ACTION_EXPORT = "top.nephari.TEST_EXPORT"       // ★★ r229（乙-40 · A4）：导出会话（status/seed/md/txt/json/image/batch/big/cleanup）→ files/last-export.json
        const val ACTION_FAV = "top.nephari.TEST_FAV"             // ★★ r232（乙-43 · A3）：收藏 / 文件夹（status/seed/fav/unfav/list/pin/archive/folder-*/reopen/backup-rt/cleanup）→ files/last-fav.json
        const val ACTION_BRANCH = "top.nephari.TEST_BRANCH"       // ★★ r233（乙-44 · A2）：编辑 / 重发 / 分支（status/seed/branch/list/switch/edit-text/export/reopen/cleanup）→ files/last-branch.json
        const val ACTION_SKILL = "top.nephari.TEST_SKILL"         // ★★ r234（乙-45 · A5）：技能库（status/seed/new/edit/dup/del/up/down/list/apply/insert/reopen/backup-rt/cleanup）→ files/last-skill.json
        const val ACTION_MCP = "top.nephari.TEST_MCP"             // ★★ r236（乙-47）：MCP 服务器（status/add/connect/connfail/list/call/export/backup-rt/token/reopen/cleanup）→ files/last-mcp.json
        const val ACTION_WORLDINFO = "top.nephari.TEST_WORLDINFO" // ★★ r237（乙-48 · A6）：世界书（status/seed/trigger/inject/engine/mount/export-st/roundtrip/reopen/backup-rt/cleanup）→ files/last-worldinfo.json
        const val ACTION_NAV = "top.nephari.TEST_NAV"             // ★★ r238（乙-49 · A9）：统一导航（status/open/setlast/cleanup）→ files/last-nav.json
        const val ACTION_THINKATTACH = "top.nephari.TEST_THINKATTACH" // ★★ r240（乙-51 · A12）：思考段/附件 UI（status/seed/stream/reopen/export/cleanup）→ files/last-thinkattach.json
        const val ACTION_SBDIRS = "top.nephari.TEST_SBDIRS"       // ★★ r241（乙-52 · A11）：多套沙盒各自绑不同可写目录 → files/last-sbdirs.json
        const val ACTION_LOCCARD = "top.nephari.TEST_LOCCARD"     // ★★ r293（P2）：位置卡片兑底（manual/map/auto/perm）→ files/last-loccard.json
        /** 动画验收演示会话标题（✗ 只碰这一个名字） */
        private const val ANIM_TITLE = "动画验收·r218"
        /** 演示会话标题（seed 建 / cleanup 按此名删 —— 只碰这一个名字，✗ 不动用户其它会话） */
        private const val DEMO_TITLE = "UI验收·药丸"
        const val TAG = "NephosTest"
        /** ★★ r232（乙-43）：演示会话标题前缀 / 摘录与文件夹名标记（cleanup 只碰带标记的，✗ 不动用户数据） */
        private const val TITLE_MARK = "收藏验收"
        private const val MARK = "收藏验收"
        /** ★★ r233（乙-44 · A2）：分支验收专用标记（cleanup 只碰带此标记的） */
        private const val TITLE_MARK_B = "分支验收"
        private const val MARK_B = "分支验收"
        // ★★ r234（乙-45 · A5）：技能库验收标记
        private const val MARK_S = "技能验收"
        /** ★★ r236（乙-47）：MCP 验收专用标记（cleanup 只碰带此标记的） */
        private const val MARK_M = "MCP验收"
        /** ★★ r237（乙-48 · A6）：世界书验收标记（cleanup 只碰带此标记的） */
        private const val MARK_W = "世界书验收"
        private const val MARK_T = "思考附件验收"
    }
}
