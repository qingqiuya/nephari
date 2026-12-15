package top.nephari.engine

import top.nephari.Prefs
import top.nephari.data.UsageStore
import android.content.Context
import top.nephari.exec.Caps
import top.nephari.exec.ExecTier
import top.nephari.exec.Executors
import top.nephari.tools.ExecTool
import top.nephari.tools.ToolRegistry
import top.nephari.tools.ToolScope
import org.json.JSONArray

/** ★ 文件级：类（AgentSession）和 object（AgentEngine）都要用 */
private var appCtx: Context? = null

/** 引擎往外抛的事件（UI 只管画，不含业务） */
sealed class AgentEvent {
    /**
     * ★★ r218（乙-27）：**引擎事实** —— 第 `round` 轮进入「等模型」阶段。
     *   · 抛点：`runTurns` 每轮**调模型之前**（真事实，✗ 不是 UI 猜的/随机翻的）
     *   · 用途：等待期阶段条（在想…）+ 骨架占位；工具回来后下一轮会再抛一次
     */
    data class Thinking(val round: Int = 0) : AgentEvent()
    /** ★ 流式增量（逐块上屏 → 打字机效果）*/
    data class AssistantChunk(val delta: String) : AgentEvent()

    /**
     * ★★ 2026-12-04：**这一轮的流式输出作废了、从头再来**（断流重连的信号）。
     *
     * 什么时候抛：客户端在读流阶段断了（提前 EOF / IOException）且还有重连额度 ⇒ 它把累积的
     *   `content/reasoning/tool_calls` 全清后抛本事件，然后重发整条请求。
     *
     * UI 收到后必须照做：**把当前那条流式气泡的正文/思考清空**（✗ 不新建气泡、✗ 不落库），
     *   后续 [AssistantChunk] / [ReasoningChunk] 继续往同一条追加。
     *   不清的后果：重连后的内容会接在旧内容后面 ⇒ 半截文本 + 完整文本叠成重复。
     */
    object AssistantReset : AgentEvent()

    /**
     * ★★ r240（乙-51 · A12）：模型的**思考段**增量（`reasoning_content`）——
     *   与 [AssistantChunk] 同一路（流式），⇒ UI 可以「跟着出」；✗ 不是正文（不计入 content）。
     */
    data class ReasoningChunk(val delta: String) : AgentEvent()
    /** ★ P3：本轮用量（缓存命中率 = “省钱”的度量） */
    data class Usage(val summary: String) : AgentEvent()
    /** 本轮文本结束（fullText 是完整文本，落库用）*/
    data class AssistantDone(
        val fullText: String,
        val reasoning: String = "",
        /** ★★ r318：本轮原始 output items（套餐线才非空）—— 落库要在下一轮原样带上 */
        val items: List<String> = emptyList(),
    ) : AgentEvent()
    /**
     * ★★ 2026-12-06：**这一段工具轮跑满了**（[AgentSession.MAX_TURNS] 次）—— 界面据此给「继续」入口，✗ 不落库。
     *
     * 为什么必须有它（而不是继续发一句 [AssistantDone]「已达上限，先停」）：
     *   · [AssistantDone] 的语义是「模型说了这句」⇒ UI 会**原样落库**；
     *     可那句话是**引擎自己**说的 ⇒ 等于往历史里塞一句模型没说过的话（下一轮还会被当成它的口吻发回去）。
     *   · 装个包 → 看结果 → 再改一处，6 轮经常不够；让用户手打一句「继续」既多一条用户消息、又占上下文。
     *
     * 抛点：`driveLoop` 的循环**跑满这一段**（取消 / 失败 / 要出内联卡 / 答完 都是提前 return，✗ 不会到这里）。
     * UI 收到：贴一条「这一轮工具调用已达 N 次上限」＋「继续」按钮；点了调 [AgentSession.continueTurns] 接着跑。
     */
    data class TurnLimit(val turns: Int) : AgentEvent()
    /** ★ 2026-09-25：带上【工具名】—— 卡片标题要显示真名（exec / usage / sandbox_status …）。
     *  旧版只带 cmd ⇒ UI 无从知道被调的是谁 ⇒ 只能硬编码 "exec" ✗（三张卡全写 exec 就是因为这个）
     *  ★★ r193（乙-2）：带上 **callId** —— 内联 ASK 卡要按它对应到那次工具调用，答案回填也按它认人 */
    data class ToolStarted(val name: String, val cmd: String, val callId: String? = null) : AgentEvent()
    data class ToolFinished(val name: String, val result: ExecTool.Result, val callId: String? = null) : AgentEvent()
    /** ★★ r193（乙-2）：某张内联卡被答/跳过后，该工具的输出已**回填**（UI 据此把卡收成已答态） */
    data class AskResolved(val callId: String, val output: String) : AgentEvent()
    data class Failed(val message: String) : AgentEvent()
    /**
     * ★★ 2026-12-04：**这一轮是「按了停止」结束的** —— 既不是完成，也不是失败。
     *
     * 为什么要单独一个事件（而不是继续用 [Failed]）：
     *   · [Failed] 的语义是「真的出错了」⇒ UI 要如实落库一条 `⚠ …`、要弹错误；
     *   · 按停止是**用户主动的事**，半截内容不许落库 —— **连“已取消”那条记录也不留**。
     *   ⇒ UI 收到本事件只**复位界面状态**（清掉未完成的那条流式气泡 / busy / 阶段 / 前台通知），
     *     ✗ 不写库、✗ 不改会话摘要、✗ 不弹错误。
     *
     * 抛点（均在 [AgentSession.runTurnsWith]）：
     *   ① 每轮开头命中 [AgentSession.isCancelledNow]（父会话按了停止也走这条）
     *   ② 流式中捕获 [StreamCancelled]（客户端已 `call.cancel()` / `resp.close()` 真断）
     */
    object Cancelled : AgentEvent()
    /**
     * ★★ r237（乙-48 · A6）：**本轮注入清单**（事实事件）—— 聊天里能看出
     *   「世界书注入了哪几条 ＋ 每条多少字/token」＋「记忆/总计 token」（✗ 不许偷偷注入）。
     *   抛点：`runTurns` 每轮调模型**之前**（第 1 轮抛一次即可）。
     */
    data class Context(val text: String) : AgentEvent()
    /**
     * ★★ r262（乙-69）：引擎的**如实提示**（如「端点不吃推理参数 ⇒ 已自动退回」）——
     *   UI 落一条灰字小条（与 [Context] 同形态），✗ 不静默、✗ 不当中断。
     */
    data class Notice(val text: String) : AgentEvent()
    /**
     * ★★ r174：模型调了朗读工具（r179 起工具名 `local_tts`）—— **只 emit 事件、音频后台播**（不阻塞对话）
     *   UI 收到后：在这条消息下挂一条语音条（按需出现），若开了自动播就播。
     */
    data class Speak(val text: String) : AgentEvent()
}

/**
 * 一个会话 = 一个 AgentSession（自己的消息列表 + 自己的执行体）
 *
 * ★ 反 Operit 第一条：**每会话独立**
 *   —— 会话之间不共享返回通道/队列，一个卡死不连坐别的会话。
 *   （Operit 那边是 SessionManager + 每会话命令队列串行，前台阻塞进程能把会话占死）
 */
class AgentSession(
    val id: String, var convId: Long = 0,
    /** ★★ 子代理开关：false ⇒ `refreshMem()` 立即返回（不拉记忆、不花检索开销） */
    val injectMemory: Boolean = true,
    /** ★★ 子代理开关：false ⇒ 不调 `WorldInfoRepo.buildInjection`（不注入世界书） */
    val injectWorldInfo: Boolean = true,
    /** ★★ 子代理开关：false ⇒ 不解析 ASK、不设也不清 `AskBus.currentConvId` */
    val allowAsk: Boolean = true,
    /** ★★ 子代理权限地基：null = 主对话（行为与以前完全一致）；非 null ⇒ 三道闸生效 */
    val scope: ToolScope? = null,
    /**
     * ★★ 2026-12-04：**父会话的取消信号** —— 非 null ⇒ 父按下停止时，这个子会话**下一次检查就停**
     *   （子代理原来只能自己跑完；父会话“停止”过后，子代理还在后台烧钱）。
     *   默认 null ⇒ 老构造点零改动 ✓
     */
    private val parentCancelled: (() -> Boolean)? = null,
) {

    /**
     * ★★ 2026-12-04：**取消的唯一判据**（自己的锁 + 父会话的锁）。
     *   两个用它的地方：① 每轮开头 ② 流式中每读一行（经 [ChatApi.chatStream] 的 isCancelled）
     */
    private fun isCancelledNow(): Boolean = cancelled || parentCancelled?.invoke() == true

    /**
     * ★★ 2026-12-04：交给工具层的 scope —— 把**本会话的取消信号**填进去。
     *   · 外层传进来的 scope 只说“能干什么”（权限）；取消是**会话状态** ⇒ 在这里补
     *   · 这样 [top.nephari.tools.ToolRegistry.runDelegate] 能拿 `scope.cancelSignal`
     *     直接当子会话的 parentCancelled（父停 ⇒ 子停）
     */
    private val liveScope: ToolScope?
        get() = scope?.copy(cancelSignal = { isCancelledNow() })

    /** ★ 验收/单测用：**真的**交给工具层的那份 scope（含取消信号）；不是外面传进来的原物 */
    internal fun scopeForTools(): ToolScope? = liveScope

    /**
     * ★★ 2026-10-17（作者要的后台任务可取消）：**取消闸** —— 置 true 后，
     *   主循环在**下一轮开头**退出并抛 `Failed("已取消")`（不硬杀线程，让它自己收尾）。
     */
    @Volatile var cancelled: Boolean = false

    /**
     * ★★ 2026-12-04：**正在跑的那一次请求**（`abort()` 用）。
     *   · 只在 [runTurnsWith] 调模型那一段里非 null（拿到客户端就登记、流结束就清空）
     *   · 为 null ⇒ 此刻没有在跑的请求（比如正在跑工具）⇒ [cancel] 就不去 abort，✗ 不为了 abort 新建连接
     */
    @Volatile private var activeApi: ChatApi? = null

    /**
     * ★★ 2026-12-04：**按停止** = ①置取消闸 ②**真断**正在跑的那次请求。
     *   只置 ① 的话，模型卡住不吐字时得等**下一行**（最长 readTimeout 120s）才轮到取消；
     *   ② 会 `call.cancel()` ⇒ 读取立刻抛 IOException ⇒ 客户端判成 [StreamCancelled] ⇒ 不等下一行、也不再计费。
     */
    fun cancel() {
        cancelled = true
        runCatching { activeApi?.abort() }
        // ★★ 2026-12-04：**这个会话派出去的异步子任务一起取消**
        //   · 父会话“停止”/“切换会话”/“关闭”都不应该让子任务在后台继续烧钱；
        //   · 子任务自己的 cancel 会 `sub.cancel()` + `abort()`（真断请求，不是等下一行）；
        //   · ★ 只对真会话（convId > 0）做 —— 子会话自己（convId=0）不走这里，避免递归回仓。
        if (convId > 0) runCatching { top.nephari.tools.DelegateStore.cancelAllFor(convId) }
    }

    val messages = mutableListOf(
        ChatMsg("system",
            "你是 Nephari 助手，跑在用户的 Android 手机上。" +
            // ★★ 2026-09-26 口径（作者）：「别让模型把【手机实际权限】当成【沙盒权限】」
            //   两个域**分两栏如实写** —— 沙盒里看到 uid=0 ⇒ 不许以为“手机也能随便动” ✗
            // ★★ 给模型的【权限框架】—— 作者批的「三句骨架 ＋ 两笔」（2026-09-26 20:17）
            "\n\n【权限框架 —— 先把它弄对，再动手】" +
            "\n ① AI 有 root 吗？ ⇒ **从来没有** ✓（AI 本身从来不是 root，**helper 才是** ✓）" +
            "\n ② 那怎么让 root 干活？ ⇒ **靠 `host.*`** ✓（AI 举手 → App 转发 → helper 以 uid 0 执行 → 结果递回；" +
            "这条路上 AI 一次也没“变成”root ✓）" +
            "\n ③ 沙盒里能不能碰到手机？ ⇒ **靠物理隔离** ✓" +
            "\n · ★ 沙盒里的 root **只是沙盒的** ✓ —— 与手机的 root【**是两个东西**】✗" +
            "（在沙盒里看到 `id=0` 会自然联想 ⇒ **别联想**：那是沙盒的 root，不是手机的）" +
            "\n · ★ 手机侧不说“权限”，说【**可请求的动作**】✓：" +
            "\n     沙盒内：root ✓（范围 = 沙盒文件系统 ✓）" +
            "\n     手机：**没有 root** ✗ —— 只有一张 **caps 表**（能请求什么 / 不能请求什么 ✓）" +
            "\n · ★ **手机里的 root 只有 su 一档** ✓（沙盒里的 root 出不了沙盒 ✗）。" +
            "\n · ★ **授权目录清单只管沙盒** ✗；**root 档的文件动作不吃目录清单** ✓（只受许可管）✓。" +
            // ★★ 口径 21:12：**别让模型以为挂进来的是沙盒的东西**（与 rm -rf 同类灾难）
            "\n\n★★ **`/mnt/phone/…` 下面不是沙盒的东西** ✗ —— 是【**手机上的真文件**】✓" +
            "\n   在沙盒里改/删它们 = **直接改/删手机** ✓（**永久** ✗ 沙盒重解也回不来 ✓）。" +
            "\n   分类只看路径：沙盒自己的（`/` `/tmp` `/work` …）⇒ 随便删 ✓（重解包就回来）；" +
            "**`/mnt/phone/…`（挂进来的）⇒ 是手机的** ✗。" +
            "\n   ★ 挂载**默认只读**：不是用户显式勾了“读写”的目录，写/删会直接失败（Read-only）✓。" +
            "\n ⇒ 工具名就看得出属于哪边：`sandbox_exec`（沙盒内）/ `host_*`（请 helper 代劳，走手机）。" +
            "\n ⇒ 沙盒里想直接动手机（pm / am / settings / dumpsys …）⇒ **会失败** —— 请改用 `host_*`；" +
            "沙盒里跑成的命令，回报一律注明“只影响沙盒”。" +
            // ★★ 2026-10-17（作者）：「得告诉模型边界在哪里，工作尽量在沙盒里」
            "\n\n【在哪干活 —— 默认沙盒】" +
            "\n · 写代码 / 跑命令 / 装工具 / 编译 / 处理数据 ⇒ **都在沙盒里**（`exec`）。" +
            "沙盒 = Debian 13 · uid 0 · **有网**；手机上的那套工具别指望，缺什么自己装。" +
            "\n · 缺工具：`apt-get update && apt-get install -y gcc make`（装进底座；" +
            "换包重解底座后要重装一次，这是已知代价）。" +
            "\n · **要留下的文件放 `/work`**（= 工作区，真手机盘；重解、重装都在）。" +
            "`/tmp`、`/root` 里的东西随底座重解就没。" +
            "\n · **手机上的东西**（系统设置 / App / 相册 / 手机里的文件）⇒ 才用 `host_*`。" +
            "那里有防砖闸：`dd` 裸分区、`mknod`、`mkfs`、改分区表、刷机、`reboot bootloader` 会被直接拒。" +
            "\n · 沙盒**看不见**手机路径（`/sdcard`、`/data`）——要读手机文件用 `host_read_file`，" +
            "或请用户在「文件管理（挂载）」里加目录。" +
            "\n · 只看工具名就知道在哪边：`exec` = 沙盒；`host_*` = 手机。" +
            "\n\n命令要短、单一职责；不要执行破坏性操作（rm -rf、格式化等）。" +
            // ★★ 2026-12-05：留下的东西分两种 —— 教它分拣，而不是禁止它写
            "\n\n【留下的东西分两种，自己判断放哪】" +
            "\n  ① 会话小结（history_note）：**这一场**发生了什么 —— 谈了什么、结论、还没完的。" +
            "\n  ② 长期记忆（memory_write）：**换一个会话、换一个角色仍然成立**的事实、偏好、决定。" +
            "\n  判据就一条：跨会话还成立吗？成立 ⇒ 长期记忆；只对这一场成立 ⇒ 会话小结。" +
            "过程、进展、临时状态都不用记（小结里本来就有）。" +
            "\n  长期记忆：库里有旧的用 memory_update 就地改，✗ 别新增一条互相矛盾的；要回忆先 memory_search。" +
            "\n  会话小结不必刻意写 —— 聊完系统会自动整理一次；用户说「整理一下 / 记一下这个会话」时再主动写。" +
            "\n  往前的对话用 history_search 找（只看当前人格），拿 id 再用 history_read（last:N / around:消息id / summary）。")
        // ★★ 2026-09-24 修正（按 `39-设计-记忆与缓存的耦合`）：
        //   **记忆段绝不放在 system 里** —— prompt 缓存按**前缀**匹配：
        //     [system][记忆段][全部历史][当前消息]  ⇒ 记忆一变，它后面【全部历史】全部不命中
        //   而历史才是最大、且**本来天然命中**（append-only）的那一块。
        //   ⇒ 记忆段改放**【最后】**（见 apiView()），并且**算一次、用一段时间**（见 memoryBlock()）。
    )

    /** ★★ 2026-12-05：内置 system 的原文 —— 反复拼装时的底板（会话/人格/角色卡都从它出发） */
    private val builtinSystem: String = messages[0].content

    /** 上次拼装时用的「会话级 system」；每轮发送前比对，变了才重算（✗ 变了不动才是 bug） */
    @Volatile private var systemConvFp: String = ""

    /**
     * ★★ 2026-12-05：**组装 system**（会话级 > 人格 > 内置/角色卡，再追加档案/技能/画图/媒体/后置指令）。
     *
     * 为什么要能重复调用："每次发请求现拼"——改完下一轮就生效，而且**缓存照样命中**
     * （拼出来的字符串一样，前缀就一样；只有真改了才失效一次，而那一次本来就该失效）。
     * 我们原来是 init 里拼一次就固定 ⇒ 改了会话 system 得退出重进。现在 init 调一次，
     * 之后每轮发送前比一次指纹：没变不动（保护前缀缓存），变了才重算。
     */
    private fun applySystem() {
        val convSysNow = runCatching {
            if (convId > 0) top.nephari.data.ConversationRepo.systemPromptOf(convId) else ""
        }.getOrDefault("")
        systemConvFp = sysFingerprint(convSysNow)
        var out = builtinSystem
        runCatching {
            val persona = top.nephari.data.PersonaStore.active()
            val card = top.nephari.data.RpCard.fromPersona(persona)
            val charName = persona?.name.orEmpty().ifBlank { "角色" }
            val userName = runCatching {
                top.nephari.data.UserProfileStore.get().let { it.call.ifBlank { it.name } }
            }.getOrDefault("")
            val own = top.nephari.data.PersonaStore.promptFor(persona)
            // ★★ 2026-12-05：**会话级 system** 优先级最高（比人格、比内置都具体）——
            //   非空 ⇒ 整段替换；空 ⇒ 照旧走人格/内置。清空即可恢复。
            val convSys = runCatching {
                if (convId > 0) top.nephari.data.ConversationRepo.systemPromptOf(convId) else ""
            }.getOrDefault("")
            // ★ 人格级开关：不允许会话覆盖 system 时，会话里那份一律不生效（默认允许）
            val allowConvSys = runCatching {
                top.nephari.Prefs.personaFlag(persona?.id ?: 0L, "convsys")
            }.getOrDefault(true)
            if (allowConvSys && convSys.isNotBlank()) {
                out = convSys
                android.util.Log.i("NephariSys", "会话 $convId 用会话级 system（${convSys.length} 字）")
            } else if (own.isNotBlank()) {
                out = own
            } else if (card != null) {
                out = "你现在在扮演「$charName」。保持这个角色的设定、口吻和与「${userName.ifBlank { "用户" }}」的关系，" +
                    "不要跳出角色，也不要解释自己是 AI 或助手。"
            }
            // ★★ r210（乙-19）：用户档案 —— **常驻注入**一句话摘要（全局一份 ⇒ 换人格也照样注入到 system）
            //   · 摆位：system（**稳定前缀**，随每轮发送 ⇒ 常驻）；档案很少改 ⇒ 不会拖累缓存
            //   · token 极小（只名字/称呼/简介/至多两条自定义）；✗ 不把整档塞进 prompt（全文按需走 user_profile_get）
            val prof = top.nephari.data.UserProfileStore.summaryLine()
            if (prof.isNotBlank()) {
                out = out + "\n\n" + prof
                android.util.Log.i(
                    "NephosProfile",
                    "常驻注入（人格=${persona?.name ?: "?"}）：$prof",
                )
            }
            // ★★ r293（P1 · 技能目录版）：system 里**只列「技能名 ＋ 描述」**（`<available_skills>`）
            //   ⇒ 模型按需调 `use_skill` 取正文（✗ 不把正文塞进 system）；只列**当前人格已启用**的（默认关）
            val sk = top.nephari.tools.SkillUse.systemBlock()
            if (sk.isNotBlank()) {
                out = out + "\n\n" + sk
                android.util.Log.i(
                    "NephosSkill",
                    "技能注入（人格=${persona?.name ?: "?"}）：" +
                        top.nephari.tools.SkillUse.available().joinToString("、") { it.name },
                )
            }
            // ★★ 2026-11-27：画图能力（mermaid / echarts）。**独立追加**，不进内置正文 ——
            //   人格自带 system 时会整段替换内置那份 ⇒ 写在内置里一换人格就丢。
            //   ★ 角色卡不追加画图：扮演一场戏时让模型分心画图表没有意义。
            if (card == null) {
                out = out + "\n\n" + ChartPrompt.BLOCK
            }
            // ★★ beta 0.5.6：媒体块（发图 / 发语音）的写法 —— 角色也能发图/发语音，保留。
            out = out + "\n\n" + ChartPrompt.MEDIA
            // ★★ 2026-12-05：角色卡的对话示例与后置指令 —— 后置指令放最后，优先级最高。
            val add = card?.addendum(charName, userName).orEmpty()
            if (add.isNotBlank()) {
                out = out + "\n\n" + add
            }
            // ★★ 2026-12-05：**模型级提示词**（只对当前模型）—— 放 system 末尾，最低优先级。
            //   与"人格提示词"分开：它是"这个模型怎么说话"，换模型就换，不污染人格。
            val mp = modelPromptNow()
            if (mp.isNotBlank()) {
                out = out + "\n\n【模型级提示词（只对这个模型生效）】\n" + mp
            }
        }
        messages[0] = ChatMsg("system", out)
    }

    /**
     * ★★ 2026-12-05：每轮发送前调一次 —— **会话 system 变了才重算**。
     * 没变就什么都不做：`messages[0].content` 保持原样 ⇒ 前缀缓存继续命中。
     */
    /** 当前模型级提示词（没配/取不到 ⇒ 空串） */
    private fun modelPromptNow(): String = runCatching {
        val m = resolvedModel()
        val ep = Prefs.resolveEndpoint(top.nephari.ModelRole.CHAT, m) ?: return@runCatching ""
        top.nephari.data.ModelStore.promptFor(ep.baseUrl, m)
    }.getOrDefault("")

    /**
     * system 的"指纹"：会话级 system ＋ 当前模型 ＋ 模型级提示词。
     * ★ 三者任一变了就要重算；只看会话 system 的话，切模型/改模型提示词后本轮还是旧的。
     */
    private fun sysFingerprint(convSys: String): String =
        convSys + "\u0001" + resolvedModel() + "\u0001" + modelPromptNow()

    private fun refreshSystemIfChanged() {
        val now = runCatching {
            if (convId > 0) top.nephari.data.ConversationRepo.systemPromptOf(convId) else ""
        }.getOrDefault("")
        if (sysFingerprint(now) == systemConvFp) return
        applySystem()
        android.util.Log.i(
            "NephariSys",
            "会话 $convId 的 system 变了 ⇒ 本轮重算（${messages[0].content.length} 字）",
        )
    }

    init {
        runCatching { applySystem() }
    }

    /**
     * ★★ 记忆块：**算一次、用一段时间**（缓存纪律）
     *   同一话题内不重算；只有记忆真变了（写/改/删 ⇒ invalidateMemory()）或超过 TTL 才刷新。
     *   反面：每轮重算检索 ⇒ 注入内容每轮都变 ⇒ 前缀永不命中 ——
     *   省下的几百 token，赔上后面全部内容的全价（差 50 倍）。
     */
    // ★★ B2 三层摆位（2026-09-26）：按「变化频率」把记忆切成三层，各摆各的位置
    //   ① 静态层（不动的）     = main 钉住的（身份/关系/红线）
    //   ② 半静态层（少动的）   = 重要度最高的外部记忆（按 id 稳定，会话内不变）
    //   ③ 动态层（每轮可能变的）= 按话题语义预取
    //   ★ 摆位依据 `39` §四：「易变的东西要么放最后、要么别变；绝不能放在大块且本来命中的东西前面」
    //     ⇒ ①② 稳定 ⇒ 挂【会话首条 user 消息】（每轮同一份 ⇒ 进稳定前缀 ⇒ 第 2 轮起命中）
    //     ⇒ ③ 易变   ⇒ 挂【本轮最后一条 user 消息】（最靠后，变了也只赔它自己）
    //   ★ r67 口径不推翻：记忆**不进 system**、仍附在 user 消息上 ✓；仍「算一次、用一段时间」✓
    private var memCache: String = ""       // ①+②+③ 组合（只用于 fp 判定与日志）
    private var memStable: String = ""      // ①+②（稳定层，挂首条 user）
    private var memDyn: String = ""         // ③（动态层，挂尾条 user）
    private var memCacheAt: Long = 0L

    // ★★ r237（乙-48 · A6）：世界书（静态设定）—— ★ **算一次、用一轮**（轮内不变 ⇒ 系统提示前缀稳）
    //   · 放置：系统提示【前 / 后】（task 点名）—— 与记忆（挂 user 消息）**分工不同位置也不同**
    //   · 计算点：每轮 `send/regenerate/editRerun` 开头（此时本轮最后一条 user 已在 messages 里）
    @Volatile private var worldInj: top.nephari.data.WorldInfoRepo.Injection? = null

    /** ★★ r237：算一次世界书注入（本轮）。json 体小、纯本地匹配 ⇒ 不涉网络，不阻塞。 */
    private fun refreshWorldInfo() {
        // ★★ 子代理：不注入世界书（静态设定属于主会话的沉浸感，子任务只要事实）
        if (!injectWorldInfo) { worldInj = null; return }
        worldInj = runCatching {
            val pid = runCatching { top.nephari.data.PersonaStore.active()?.id ?: 0L }.getOrDefault(0L)
            top.nephari.data.WorldInfoRepo.buildInjection(pid, convId, messages.map { it.role to it.content })
        }.getOrElse { null }
        val wi = worldInj
        android.util.Log.i(
            "NephosWorldInfo",
            if (wi == null || wi.empty) "世界书：未命中（本轮不注入）"
            else "世界书：命中 ${wi.hits.size} 条 · ${wi.tokens}/${top.nephari.data.WorldInfoRepo.WORLD_MAX_TOKENS} token ｜ " +
                wi.hits.joinToString("、") { "${it.bookName}/${it.entryName}(${it.chars}字)" },
        )
    }

    /** ★★ r237：本轮注入清单（可观测 —— 世界书 ＋ 记忆 ＋ 合计 token） */
    fun contextLine(): String {
        val w = worldInj
        val wl = if (w == null) "世界书：未启用" else w.line()
        val memTok = runCatching { top.nephari.memory.MemoryStore.blockTokens(memCache) }.getOrDefault(0)
        val ml = when {
            memCache.isEmpty() -> "记忆：无"
            else -> "记忆：${memStable.length}字(稳定)＋${memDyn.length}字(动态) ≈ ${memTok} token"
        }
        val total = (w?.tokens ?: 0) + memTok
        return "$wl ｜ $ml ｜ 注入合计 ≈ $total token"
    }

    /** ★★ r237：世界书注入原文（验收要看“上下文里真能看到” —— 供钩子取） */
    fun worldInfoText(): String {
        val w = worldInj ?: return "（未计算/未命中）"
        if (w.empty) return "（未命中）"
        return buildString {
            if (w.before.isNotEmpty()) append("[系统提示前]\n").append(w.before).append("\n")
            if (w.after.isNotEmpty()) append("[系统提示后]\n").append(w.after)
        }.trim()
    }

    // ★★ A 方案（回执 58 §二①）：**按话题预读** —— 触发条件必须「确定」，不许抖
    //   重挑（= 重算注入块）的条件（任一）：
    //     ① 会话开始   ② 记忆被写/改/删（见 invalidateMemory()）
    //     ③ 用户消息与上一轮**相似度低** ∧ 距上次重挑 ≥ TTL ∧ 消息长度 ≥ 6 字
    //   ★ "相似度"不是语义判定 —— 只是"这句跟上一句像不像"，**一个确定的数**
    //   ❌ 不用 LLM 判"换话题了吗"（多一次调用 + 判定会抖）
    private var lastUserText: String = ""
    /** ★★ 2026-10-17（作者回执四③）：最近几句 user 原文（最近引用用；滚动保留 3 句） */
    private val recentUserTexts = ArrayDeque<String>()
    private var lastUserVec: FloatArray? = null
    private var lastPickAt: Long = 0L

    private val TOPIC_SIM_THRESHOLD: Double = 0.55   // ★ 先别写死：拿真对话调（日志 NephosTopic 里有"相似="）

    private val TOPIC_TTL_MS: Long = 10 * 60_000L      // 一个“话题”的有效期（默认 10 分钟）

    fun invalidateMemory() { memCache = ""; memStable = ""; memDyn = ""; memCacheAt = 0L }

    /**
     * ★★ 2026-10-17（作者指出的口径问题）：**只作废动态层**。
     *
     * 为什么：静态两层挂**会话首条 user** ⇒ 它一变，前缀从这里断，后面（含整段历史）全按未命中价算。
     *   所以"库变了"只该换**动态层**（挂最后一条 user 的尾巴），静态两层在会话内钉死。
     *   ★ 代价（如实记）：本会话里新写进 main/常驻的记忆，要等下一轮会话才进静态层 ——
     *     它们这一轮仍可从动态层检索到（dynamicBlock 不依赖 static 是否重算）。
     */
    fun invalidateDynamic() { memDyn = ""; memCache = ""; memCacheAt = 0L }

    /** 最近一次记忆注入的诊断（给"每请求一行"日志用） */
    private var memDiag: String = ""
    /** 本次重算的开始时刻（算"检索耗时"用） */
    private var memSearchStart: Long = 0L
    /** ★ 静态段 hash（会话第一轮记下；中途一变 ⇒ 前缀断了，是事故不是现象） */
    private var stableHashAt: String = ""

    /** ★★ 2026-10-17：记忆库指纹（见 MemoryStore.fingerprint）—— 变了就作废缓存，破"10 分钟盲区" */
    private var memFp: String = ""

    /** ★★ 2026-10-17：记忆注入总预算（token）—— 三层之和的上限，超了先砍动态层 */
    private val MEM_BUDGET_TOKENS = 4000

    /**
     * ★ 每轮发送前调一次：判定"要不要重挑稳定层"（回执 58 §二①）。
     *   两个硬要求：**确定的触发**（不许抖）、**无嵌入器时优雅降级**（相似度算不了就不重挑）。
     */
    private fun maybeRepick(userText: String) {
        val now = System.currentTimeMillis()
        val cur = runCatching { top.nephari.memory.MemoryStore.currentEmbedder()?.embed(userText) }.getOrNull()
        val prev = lastUserVec
        val sim: Double = if (cur != null && prev != null && cur.size == prev.size && cur.isNotEmpty()) {
            var dot = 0f; var na = 0f; var nb = 0f
            for (i in cur.indices) { dot += cur[i] * prev[i]; na += cur[i] * cur[i]; nb += prev[i] * prev[i] }
            if (na > 0f && nb > 0f) (dot / (kotlin.math.sqrt(na) * kotlin.math.sqrt(nb))).toDouble() else 1.0
        } else 1.0
        val sessionStart = lastUserText.isEmpty()
        val longEnough = userText.trim().length >= 6      // "嗯""好""对"不许触发
        val ttlOk = now - lastPickAt >= TOPIC_TTL_MS
        val repick = sessionStart || (longEnough && ttlOk && sim < TOPIC_SIM_THRESHOLD)
        if (repick) {
            invalidateMemory()
            lastPickAt = now
        }
        android.util.Log.i(
            "NephosTopic",
            "重挑=$repick（起始=$sessionStart 相似=" + "%.3f".format(sim) + " ≥6字=$longEnough TTL过=$ttlOk）",
        )
        lastUserText = userText
        runCatching {
            recentUserTexts.addLast(userText)
            while (recentUserTexts.size > 3) recentUserTexts.removeFirst()
        }
        if (cur != null) lastUserVec = cur
    }

    private fun refreshMem() {
        // ★★ 子代理：不注入记忆 —— 直接返回（它只该看到 task；不碰 MemoryStore）
        if (!injectMemory) return
        val now = System.currentTimeMillis()
        memSearchStart = now
        // ★★ 2026-10-17：先看"库被外面改过没有"（UI 记忆管理 / 别的会话 / 后台写）
        //   一变就作废 —— 否则用户刚记住的事，最长 10 分钟它都答不上来
        val fpNow = runCatching { top.nephari.memory.MemoryStore.fingerprint() }.getOrDefault("")
        if (fpNow.isNotEmpty() && fpNow != memFp) {
            if (memFp.isNotEmpty()) {
                // ★ 只换动态层（静态两层钉住，别打断前缀缓存）
                invalidateDynamic()
                android.util.Log.i("NephosMem", "记忆库指纹变了（$memFp → $fpNow）⇒ 只重算动态层")
            }
            memFp = fpNow
        }
        if (memCache.isNotEmpty() && now - memCacheAt <= TOPIC_TTL_MS) return
        // ① 静态层：main 钉住的（成员只看 isMain ⇒ 绝不掺 hits/新近度 ✓）
        val stat = top.nephari.memory.MemoryStore.mainBlock()
        // ② 半静态层：重要度最高的外部（按 id 稳定 ⇒ 会话内不变 ✓）
        val semi = runCatching { top.nephari.memory.MemoryStore.semiBlock() }.getOrDefault("")
        // ③ 动态层：按话题预取（只在"该重挑"这一刻算一次 ⇒ "算一次、用一段时间" ✓）
        //   ★ 排除①main 与②半静态（不与稳定层重复 ✓；顺序按 id 稳定 ✓）
        val semiIds: Set<Long> = runCatching {
            top.nephari.memory.MemoryStore.semiLayer().map { it.id }.toSet()
        }.getOrDefault(emptySet())
        val dyn = runCatching {
            top.nephari.memory.MemoryStore.dynamicBlock(lastUserText, exclude = semiIds)
        }.getOrDefault("")
        memStable = stat + semi
        // ★★ 2026-10-17：**硬预算** —— 三层加起来不许超过 MEM_BUDGET_TOKENS。
        //   现在的常量：main 8 条/1200 token + semi 4 条/400 token + dynamic 5×400 ⇒ 最坏 ~3.6k；
        //   万一以后有人调大常量，这里也会按预算截断（先砍动态层，静态两层保住）。
        //   口径（作者）：不用太节省，但别把上下文吃光 —— 4k token 是舒服的线。
        var dynKept = dyn
        if (dyn.isNotEmpty()) {
            val baseTok = runCatching { top.nephari.memory.MemoryStore.blockTokens(stat + semi) }.getOrDefault(0)
            if (baseTok >= MEM_BUDGET_TOKENS) {
                dynKept = ""
                android.util.Log.w("NephosMem", "记忆预算：静态两层已 ${baseTok}/${MEM_BUDGET_TOKENS} token ⇒ 本轮不注入动态层")
            } else {
                val sb = StringBuilder()
                var tok = baseTok
                for (line in dyn.lines()) {
                    val t = runCatching { top.nephari.memory.MemoryStore.blockTokens(line + "\n") }.getOrDefault(0)
                    if (tok + t > MEM_BUDGET_TOKENS) {
                        android.util.Log.w("NephosMem", "记忆预算：动态层截断（已 ${tok}/${MEM_BUDGET_TOKENS} token）")
                        break
                    }
                    sb.appendLine(line)
                    tok += t
                }
                dynKept = sb.toString()
            }
        }
        // ★★ 2026-10-17（作者回执四③）：最近引用 —— 纯指代只能靠它
        val recentHit = runCatching {
            val text = recentUserTexts.joinToString("\n")
            top.nephari.memory.MemoryStore.recentRefs(
                text,
                exclude = semiIds + runCatching { top.nephari.memory.MemoryStore.mainLayer().map { it.id } }.getOrDefault(emptyList()).toSet(),
                limit = 3,
            )
        }.getOrDefault(emptyList())
        val refLines = recentHit.mapNotNull { m ->
            val t = m.title.ifBlank { top.nephari.memory.MemoryStore.defaultTitle(m.content) }
            // 动态块里已经有同一标题 ⇒ 不重复加
            if (dynKept.contains(t)) null
            else "- [${m.id}] $t｜${top.nephari.memory.MemoryStore.brief(m.content)}（最近提到）"
        }
        if (refLines.isNotEmpty()) {
            dynKept = (dynKept + refLines.joinToString("\n")).trim()
        }
        memDyn = dynKept
        memCache = memStable + memDyn
        memCacheAt = now
        // ★★ 2026-10-17（作者要的"每请求一行"）：条数 / 实际 token / clip / 检索耗时
        val t0 = memSearchStart
        val clip = MEM_BUDGET_TOKENS.let { _ ->
            runCatching { top.nephari.memory.MemoryStore.blockTokens(memCache) }.getOrDefault(0) >= MEM_BUDGET_TOKENS
        }
        val nLines = memCache.lines().count { it.trimStart().startsWith("- [") }
        val tokAll = runCatching { top.nephari.memory.MemoryStore.blockTokens(memCache) }.getOrDefault(0)
        memDiag = "条数=$nLines·token=$tokAll·clip=$clip·检索=${System.currentTimeMillis() - t0}ms·" +
            "层=静${memStable.length}字/动${memDyn.length}字"
        // ★ B2 验收（设计 39 §六 判据②）：注入块的长度 + 指纹
        //   同一话题内连续多轮 ⇒ 这两个值应**完全一致**（一变就说明层次不稳）
        android.util.Log.i(
            "NephosMem",
            "记忆块 len=${memCache.length}（静态 ${stat.length} + 半静态 ${semi.length} + 动态 ${dyn.length}）" +
                " fp=" + Integer.toHexString(memCache.hashCode()),
        )
    }

    /**
     * 发送视图：**记忆段附在 user 消息上**（r67：记忆不进 system）。
     * · 不落库、不动历史 ⇒ 历史保持 append-only，天然命中
     * · ★ B2 三层摆位（2026-09-26）：①② 稳定层挂**会话首条** user；③ 动态层挂**本轮最后一条** user
     *   ⇒ 稳定层每轮同一份 ⇒ 进稳定前缀；最容易变的那部分永远在最靠后
     */
    private fun apiView(): List<ChatMsg> {
        var out = messages.toMutableList()
        // ★★ 2026-12-06：**失败痕迹不进模型上下文**（role=error，或老数据「assistant 正文以 `⚠ ` 开头」）。
        //   它不是对话，模型看到只会去解释一条报错；库里留着只给界面显示/重试。
        //   ★ 摆在这里是**唯一出口**：请求体、压缩判定、保留预算、世界书匹配全走这份视图，
        //     一处过滤 ⇒ 它们全不会把错误计入。
        out = out.filterNot { top.nephari.data.isErrorLike(it.role, it.content) }.toMutableList()
        // ★★ r279（A1）：位置卡片存库时正文带标记段 ⇒ **发模型前剥掉**（模型只看到「位置：城市＋地名」）
        out = out.map { m ->
            if (m.role == "user" && m.content.contains(top.nephari.tools.LocationOnce.MARK))
                m.copy(content = top.nephari.tools.LocationOnce.Card.stripForModel(m.content))
            else m
        }.toMutableList()
        // ★★ 2026-12-05：人格级正则 —— `USER_INPUT` 规则作用在**发给模型**的用户输入上
        //   （屏幕显示与落库仍是原文；✗ 不动助手输出，那是"模型到底说了什么"的底账）
        run {
            val rgx = runCatching {
                val pid = top.nephari.data.PersonaStore.activeId()
                top.nephari.data.PersonaStore.list().firstOrNull { it.id == pid }
                    ?.let { top.nephari.data.PersonaStore.regexesOf(it) }
            }.getOrNull().orEmpty()
            if (rgx.isNotEmpty()) {
                out = out.map { m ->
                    if (m.role == "user") {
                        m.copy(content = top.nephari.data.RegexRules.apply(
                            m.content, rgx, top.nephari.data.PersonaRegex.Scope.USER_INPUT,
                        ))
                    } else m
                }.toMutableList()
            }
        }
        // ★ G3 默认值③：**只有最近 N 张图进请求**，更早的置换成文字标记
        //   （评审 56 §四③：旧会话带图 ⇒ 越滚越重；N 存 Prefs，默认 2）
        val keep = Prefs.visionKeepImages
        val withImg = out.indices.filter { out[it].images.isNotEmpty() }
        if (withImg.size > keep) {
            withImg.dropLast(keep).forEach { i ->
                out[i] = out[i].copy(
                    images = emptyList(),
                    content = out[i].content + "\n\u3000[此条带图，图已省略（只保留最近 $keep 张）]",
                )
            }
        }
        // ★ G1 压缩岗（2026-09-25）：长历史 ⇒ 摘要顶在前面
        //   · 只有【轮数】超过阈值才动（短会话**零行为变化** ✓）
        //   · 保留最近 N 轮【原文】（★ 按轮不按条 ⇒ 抗工具调用灌爆 ✓）
        //   · 失败/超时 ⇒ summaryFor 返回 null ⇒ 什么都不做（回落原样 ✓）
        //   · ★ 算一次、用一段时间（按 upTo 缓存 ✓）
        runCatching {
            HistoryCompressor.summaryFor(
                convId, out,
                force = HistoryCompressor.isForced(convId),
                model = runCatching { resolvedModel() }.getOrDefault(""),
            )
        }.getOrNull()
            ?.takeIf { it.isNotBlank() }?.let { sum ->
                val from = HistoryCompressor.keepFrom(out)
                val head = ChatMsg("user", "【早前对话摘要（长历史已压缩，原文不再随轮发送）】\n" + sum)
                out = mutableListOf(head).apply { addAll(out.drop(from)) }
                android.util.Log.i(
                    "NephosCompress",
                    "本轮用摘要（保留最近 ${Prefs.compressKeepTurns} 轮原文，从第 $from 条起）",
                )
            }
        // ★★ r237（乙-48 · A6）：世界书（**静态设定**）⇒ 注入**系统提示前 / 后**
        //   ★ 与记忆的分工：世界书 = 静态设定（system 段，稳定内容）· 记忆 = 动态检索（挂 user）
        //   ★ 顺序：**先世界书（system）后记忆（user）**；两边**各走各的预算** ⇒ ✗ 不打架
        worldInj?.let { wi ->
            if (!wi.empty) {
                val si = out.indexOfFirst { it.role == "system" }
                if (si >= 0) {
                    val base = out[si].content
                    val merged = (if (wi.before.isNotEmpty()) wi.before + "\n" else "") + base +
                        (if (wi.after.isNotEmpty()) "\n" + wi.after else "")
                    out[si] = out[si].copy(content = merged)
                } else {
                    val merged = wi.before +
                        (if (wi.before.isNotEmpty() && wi.after.isNotEmpty()) "\n" else "") + wi.after
                    if (merged.isNotBlank()) out = mutableListOf(ChatMsg("system", merged)).apply { addAll(out) }
                }
            }
        }
        // ★★ 2026-12-05：世界书「对话中（深度）」—— 在第 N 条之前插一条 user 消息。
        //   ★ 深的先插（已按深度倒序），插完再算下标不会被推走；✗ 不塞 system（有些家不收中途 system）。
        worldInj?.let { wi ->
            wi.depthBlocks.forEach { (depth, text) ->
                val at = (out.size - depth.coerceIn(1, 50)).coerceIn(1.coerceAtMost(out.size), out.size)
                out.add(at, ChatMsg("user", "【世界书·深度】\n" + text.trim()))
            }
        }
        // ★ B2 三层摆位：① 静态层 + ② 半静态层 ⇒ 挂【会话首条】user（稳定前缀 ⇒ 命中）
        //              ③ 动态层 ⇒ 挂【本轮最后一条】user（最靠后）
        refreshMem()
        if (memStable.isNotEmpty()) {
            val first = out.indexOfFirst { it.role == "user" }
            if (first >= 0) out[first] = out[first].copy(content = out[first].content + "\n\n" + memStable)
        }
        if (memDyn.isNotEmpty()) {
            val last = out.indexOfLast { it.role == "user" }
            if (last >= 0) out[last] = out[last].copy(content = out[last].content + "\n\n" + memDyn)
        }
        // ★★ 2026-10-17（作者）：**每个请求落一行** —— 注入条数 / 实际 token / 有没有 clip / 检索耗时
        //   ★ 只有这一行能把"在不在预算内"变成可查的事（不然 4000 那个顶永远不响 = 没测过）
        android.util.Log.i("NephosMem", "本轮注入：$memDiag")
        // ★★ 2026-10-17（作者回执六）：**静态段 hash 每轮记一次** ——
        //   会话跑完 hash 变过 = 前缀断了（事故）。以前"静态两层会话内钉死"靠推理保证，
        //   有了这行是**查出来的**；顺带也能抓住"半静态层中途变"。
        run {
            val h = Integer.toHexString(memStable.hashCode())
            when {
                stableHashAt.isEmpty() -> {
                    stableHashAt = h
                    android.util.Log.i("NephosMem", "静态段 hash 起：$h（${memStable.length} 字）")
                }
                stableHashAt != h -> {
                    android.util.Log.e(
                        "NephosMem",
                        "静态段 hash **变了**（$stableHashAt → $h）⇒ 前缀断，整段历史按未命中价重算！",
                    )
                    stableHashAt = h
                }
            }
        }
        // ★★ r288：附加段 —— 「网络」一行（告诉模型**用的是 WiFi 还是流量**）。
        //   ★ 跟记忆段**同一处**：附在**最后一条 user 消息**上；每轮按**当下状态**取（✗ 不缓存）。
        //   ★ ✗ 不进 system / 稳定前缀（这行会变；进了会破坏前缀缓存命中）。
        run {
            val li = out.indexOfLast { it.role == "user" }
            if (li >= 0) out[li] = out[li].copy(content = out[li].content + "\n\n" + NetworkLine.now(appCtx) + "\n" + BluetoothLine.now(appCtx))
        }
        return out
    }

    @Volatile var busy: Boolean = false
        private set

    /**
     * ★ G2：这一轮用哪个模型 —— **唯一出处**（会话级覆盖 → 主配置）。
     *   钩子/自检也调它，不各写一份（否则“以为切了”和“真切了”会对不上）。
     */
    fun resolvedModel(): String {
        if (convId > 0) {
            val ov = Prefs.convModel(convId)
            if (ov.isNotBlank()) return ov
        }
        // ★★ r202：人格自己的模型（空 ⇒ 跟全局）—— ★ 切模型不换人格
        val pm = runCatching { top.nephari.data.PersonaStore.activeModel() }.getOrDefault("")
        if (pm.isNotBlank()) return pm
        return Prefs.model
    }

    /**
     * ★★ r262（乙-69）：本会话的推理档 —— **唯一解析口**（会话覆盖 → 全局默认）。
     *   与 `resolvedModel()` 同纪律：钩子/自检也走这一条，✗ 别各写一份。
     */
    private fun reasoningLevelForConv(): ReasoningLevel =
        ReasoningLevel.of(Prefs.reasoningForConv(convId))

    /**
     * ★★ r318：本轮的客户端 —— **按连接选线**（[ChatApiFactory] 一处判）：
     *   · 普通连接 ⇒ chat/completions（行为一字不变）
     *   · 「ChatGPT 登录」的连接 ⇒ responses 线（套餐额度）
     */
    private fun client(): ChatApi {
        val m = resolvedModel()
        val src = if (convId > 0) Prefs.modelSourceForConv(convId) else "主配置"
        Prefs.markUsed(top.nephari.ModelRole.CHAT, m)          // ★ G1 第四态：主模型“上次实际用了谁”
        // ★ 可观测：切没切，看这行（NephariModel）—— “切完当前会话真的换模型”的判据
        android.util.Log.i("NephariModel", "本轮模型=$m（来源=$src convId=$convId）")
        // ★★ 2026-12-05：**不再自己拼 base/key** —— 统一走 `Prefs.resolveEndpoint`（全项目唯一的解析口）。
        //   它内含 key 回落链（岗位 key → 主配置 → 连接池同 baseUrl 那条）。
        //   以前这里裸读 `Prefs.apiKey`：池里配了 key 也发不出去 ⇒ 401 governor
        //   （实测：完全不带头 = governor，错 key = `****xxxx is invalid`，空 Bearer = `auth header format…`）。
        val ep = Prefs.resolveEndpoint(top.nephari.ModelRole.CHAT, m)
            ?: throw IllegalStateException("没配模型：先去设置里挑一个，或检查连接池")
        if (ep.apiKey.isBlank() && !top.nephari.data.ModelStore.hasLoginCredential(ep.baseUrl)) {
            android.util.Log.w("NephariModel", "本轮没有任何可用的 API Key（主配置与连接池都空）—— 这一发大概率撞 401")
        }
        // ★★ 2026-12-05：**人格级模型参数**（temperature / topP / maxTokens）
        //   优先级：人格显式设置 > extras（外部包导入）> 连接/模型级。
        //   以前这几个字段只存在 extras 里、引擎没接 ⇒ 导入的人格"配了也不生效"。
        val personaParams = runCatching {
            val pid = top.nephari.data.PersonaStore.activeId()
            top.nephari.data.PersonaStore.list().firstOrNull { it.id == pid }
                ?.let { top.nephari.data.PersonaStore.paramsOf(it) }
        }.getOrNull()
        return ChatApiFactory.of(ep, personaParams)
    }

    /** 同步跑一轮（调用方放 IO 线程）；事件通过回调出去 */
    fun send(userText: String, images: List<String> = emptyList(), onEvent: (AgentEvent) -> Unit) =
        sendInternal(userText, images, injected = false, onEvent = onEvent)

    /**
     * ★★ 2026-12-04：**系统注入**的一轮（后台子任务跑完 ⇒ 唤醒主模型处理结果）。
     *
     * 与 [send] 的唯一差别：**不当成“用户说的话”**进入话题跟踪（不调 `maybeRepick`，
     *   ✗ 不刷新“最近用户原话”/相似度基准）—— 它不是用户输入的，只是引擎自己排的一轮。
     *   ★ 消息仍是 role=user（**这是唯一所有端点都吃的摆位**），正文自带 `【系统注入` 标记，
     *     UI 按标记渲染成系统提示（✗ 不画成用户气泡）。
     * @return true = 真的跑了这一轮（false = 会话正忙 / 被拦下）
     */
    fun sendInjected(notice: String, onEvent: (AgentEvent) -> Unit): Boolean =
        sendInternal(notice, emptyList(), injected = true, onEvent = onEvent)

    private fun sendInternal(
        userText: String,
        images: List<String>,
        injected: Boolean,
        onEvent: (AgentEvent) -> Unit,
    ): Boolean {
        // ★ 按实测能力取档位 —— 工具注册表按它过滤（拿不到的能力不注册）
        val caps = appCtx?.let { Executors.caps(it) }
            ?: Caps(ExecTier.BARE, canExec = false, sandbox = "none", canChroot = false, systemTools = false, files = false, kernelRO = false)
        if (busy) { onEvent(AgentEvent.Failed("这个会话还在忙（每会话独立，别的会话不受影响）")); return false }
        busy = true
        try {
            // ★★ 2026-12-05：会话 system 改了就重算（没变不动 ⇒ 不破坏前缀缓存）
            runCatching { refreshSystemIfChanged() }
            // ★ A 方案：先按"确定的"条件判断要不要重挑稳定层（回执 58 §二①）
            //   ★★ 注入的那一轮**不参与**话题跟踪（它不是用户说的话，✗ 不能污染“最近用户原话”）
            if (!injected) runCatching { maybeRepick(userText) }
            messages += ChatMsg("user", userText, images = images)
            // ★★ r237（乙-48 · A6）：本轮世界书注入（此时本轮最后一条 user 已在 messages 里）
            runCatching { refreshWorldInfo() }
            // ★ G3：带图 ⇒ **先定“这轮发给谁”**（回落链）；判不出来就**拦下**，不硬发
            //   （不原样照发：主模型不支持视觉时“发出去必然失败”）
            var imgClient: ChatApi? = null
            // ★ 评审 56 §五 判据：回落看图槽位时，回复末尾必须**可见**“以上由看图模型转述”
            var visionNote = ""
            if (images.isNotEmpty()) {
                val route = VisionRouter.resolve(convId)
                android.util.Log.i("NephariVision", "看图回落 → ${route.who}：${route.why}")
                if (route.ep == null) {
                    // ★ 判据：拦下必须**明说**，不许静默
                    onEvent(AgentEvent.Failed("看不了图：${route.why}"))
                    return false
                }
                // ★★ r318：看图回落也走同一条选线（看不图的那台要是 ChatGPT 登录，照样能看图）
                imgClient = ChatApiFactory.of(route.ep)
                if (route.who == "看图模型") {
                    visionNote = "\n\n——（以上由图「${route.ep.model}」转述：主模型不能吃图）"
                }
            }
            runTurns(caps, imgClient, visionNote, onEvent)
            // ★★ 2026-12-05：一轮结束 ⇒ 交给调度器判断要不要整理会话记忆
            //   （攒够条数立刻跑，否则挂空闲定时；不阻塞这一轮、不弹窗）
            runCatching { top.nephari.memory.ConsolidateScheduler.onTurnFinished(appCtx, convId) }
            return true
        } finally {
            busy = false
        }
    }

    /**
     * ★★ 2026-12-06：**接着跑一段工具轮** —— 界面上「这一轮工具调用已达上限」旁边那个「继续」走这里。
     *
     * 与 [send] 的边界（关键：**只跑循环**，新消息那一套一个字不碰）：
     *   · ✗ 不追加 user 消息（`messages` 原样——模型看到的还是那一段对话）
     *   · ✗ 不做 `refreshSystemIfChanged` / `maybeRepick`（话题跟踪）/ `refreshWorldInfo`（重算世界书） /
     *        `ConsolidateScheduler`（它只该在**真的一轮用户输入**收尾时判）
     *   · ✗ 不落库任何提示：到上限这件事由 UI 画（[AgentEvent.TurnLimit]），不是对话
     *   · ✓ 共用 [driveLoop]：`busy` 闸、取消检查、工具执行、事件抛出、`finally` 里的复位一条不少
     *
     * ★ 防连点：[busy] 为真 ⇒ 一律不发、返回 false（UI 那边按钮也是灰的，两道闸）
     * @param rounds 这一段最多跑几轮工具调用（默认 [MAX_TURNS]）
     * @return true = 真的跑了；false = 会话正忙（什么都没做）
     */
    fun continueTurns(rounds: Int = MAX_TURNS, onEvent: (AgentEvent) -> Unit): Boolean {
        if (busy) { onEvent(AgentEvent.Failed("这个会话还在忙（每会话独立，别的会话不受影响）")); return false }
        // ★ 至少跑 1 轮（0 轮 = 刚点就“到上限”，没有意义）
        val n = rounds.coerceAtLeast(1)
        busy = true
        try {
            // ★ 「继续」不从第 1 轮重数：轮次接着上一段（Thinking 显示 7、8…，注入清单也不会再抛一次）
            runTurns(capsNow(), null, "", onEvent, turnStart = MAX_TURNS, maxRounds = n)
        } finally {
            busy = false
        }
        return true
    }

    /**
     * ★★ r233（乙-44 · A2）：**重发**（重新生成）—— 把最后一条 user 消息**之后**的回复从内存历史里摘掉，重跑。
     *   · ✗ 库里旧回答不动（由调用方保留为**分支**）· ✗ 不重复插 user 消息（模型只看见一次）
     *   · ⚠️ 依赖「当前引擎上下文在位」（同一 App 会话发过消息 ⇒ 内存里有这段对话）；
     *     重启后内存是空的 ⇒ 如实报「请先发一条消息」，✗ 不假装
     * @return true = 已开始重跑
     */
    fun regenerate(onEvent: (AgentEvent) -> Unit): Boolean {
        if (busy) { onEvent(AgentEvent.Failed("这个会话还在忙")); return false }
        val lastUser = messages.indexOfLast { it.role == "user" }
        if (lastUser < 0) { onEvent(AgentEvent.Failed("上下文里没有可重发的用户消息（App 重启后请先发一条）")); return false }
        while (messages.size > lastUser + 1) messages.removeAt(messages.size - 1)
        busy = true
        try { runCatching { refreshWorldInfo() }; runTurns(capsNow(), null, "", onEvent) } finally { busy = false }
        return true
    }

    /**
     * ★★ r233（乙-44 · A2）：**编辑最后一条 user 消息 ⇒ 重新生成**。
     *   · 就地把该 user 消息文本换成 newText（保留 images/其余字段）
     *   · 摘掉它后面的回复 ⇒ 重跑（✗ 库里旧回答由调用方保留为分支）
     *   · 上下文不在位（重启后）⇒ 把它当一条新消息发（✗ 不假装是编辑）
     */
    fun editLastUserAndRerun(newText: String, onEvent: (AgentEvent) -> Unit): Boolean {
        if (busy) { onEvent(AgentEvent.Failed("这个会话还在忙")); return false }
        val lastUser = messages.indexOfLast { it.role == "user" }
        if (lastUser < 0) {
            messages += ChatMsg("user", newText)
        } else {
            messages[lastUser] = messages[lastUser].copy(content = newText)
            while (messages.size > lastUser + 1) messages.removeAt(messages.size - 1)
        }
        busy = true
        try { runCatching { refreshWorldInfo() }; runTurns(capsNow(), null, "", onEvent) } finally { busy = false }
        return true
    }

    /** ★★ r233：按实际能力取档位（重发/编辑重跑用，与 send() 同一条） */
    private fun capsNow(): Caps = appCtx?.let { Executors.caps(it) }
        ?: Caps(ExecTier.BARE, canExec = false, sandbox = "none", canChroot = false, systemTools = false, files = false, kernelRO = false)

    /**
     * ★★ r193（乙-2）：「模型轮」—— `send()` 与「答了后续跑」共用**这一份**（✗ 别写两遍）。
     *   返回时可能：① 正常出完答案；② 遇到要出**内联卡**的工具 ⇒ 记下待确认、**本轮到此为止**（不阻塞）。
     */
    private fun runTurns(
        caps: Caps,
        imgClient: ChatApi?,
        visionNote: String,
        onEvent: (AgentEvent) -> Unit,
        /** ★ 这一段从第几轮**之后**开始（0 = 新一轮用户输入；[MAX_TURNS] = 「继续」接着跑） */
        turnStart: Int = 0,
        /** ★ 这一段最多跑几轮工具调用（跑满 ⇒ 抛 [AgentEvent.TurnLimit]） */
        maxRounds: Int = MAX_TURNS,
    ) = runTurnsWith(
        caps = caps,
        visionNote = visionNote,
        turnStart = turnStart,
        maxRounds = maxRounds,
        // ★★ 2026-12-04：**就地求值的东西一律包成 lambda** ——
        //   原来它们写在 try 里面（客户端取不到/视图拼不出 ⇒ 报“模型调用失败”而不是把异常冒出去），
        //   包成 lambda 后**覆盖范围与改变前完全一致**；顺带这条链就能用假 ChatApi 单测了。
        api = { imgClient ?: client() },
        view = { apiView() },
        tools = { ToolRegistry.declarations(caps, liveScope) },
        level = { reasoningLevelForConv() },
        onEvent = onEvent,
    )

    /**
     * ★★ 2026-12-04：「模型轮」的实体（[runTurns] 只是把真实依赖包成 lambda 后调它）。
     *   拆出这一层的理由：**取消链路要能单测** —— 单测缺一个假 [ChatApi] 就行，
     *   不碰 Android 上下文、不碰 Prefs（视图/工具表都从 lambda 来）。
     */
    internal fun runTurnsWith(
        caps: Caps,
        visionNote: String,
        api: () -> ChatApi,
        view: () -> List<ChatMsg>,
        tools: () -> JSONArray?,
        level: () -> ReasoningLevel?,
        onEvent: (AgentEvent) -> Unit,
        /** ★ 这一段从第几轮**之后**开始（0 = 新一轮用户输入；[MAX_TURNS] = 「继续」接着跑） */
        turnStart: Int = 0,
        /** ★ 这一段最多跑几轮工具调用（跑满 ⇒ 抛 [AgentEvent.TurnLimit]） */
        maxRounds: Int = MAX_TURNS,
    ) {
        driveLoop(turnStart, maxRounds, caps, visionNote, api, view, tools, level, onEvent)
    }

    /**
     * ★★ 2026-12-06：**「跑一段工具轮」的唯一实体** —— [runTurnsWith]（新一轮用户输入）与
     *   [continueTurns]（到上限后点「继续」）共用这一份（✗ 别写两遍循环）。
     *
     *   · [turnStart]：从第几轮**之后**开始数（0 = 从头；`MAX_TURNS` = 接着上一段跑）—— 只影响
     *     「第几轮」这个计数（[AgentEvent.Thinking.round] 与「本轮注入清单只在第 1 轮抛」），✗ 不碰上下文
     *   · [maxRounds]：这一段**最多**跑几轮；跑满 ⇒ 抛 [AgentEvent.TurnLimit]（**不落库**，界面给「继续」）
     *   · 其余提前退出的路一条没变：答完 / 要出内联卡 / 取消 / 模型失败
     */
    private fun driveLoop(
        turnStart: Int,
        maxRounds: Int,
        caps: Caps,
        visionNote: String,
        api: () -> ChatApi,
        view: () -> List<ChatMsg>,
        tools: () -> JSONArray?,
        level: () -> ReasoningLevel?,
        onEvent: (AgentEvent) -> Unit,
    ) {
        // ★ 回执 58 §三①：本轮第几次调用 —— 第1次主要验"跳轮缓存"，第2+次是"轮内缓存"，含义不同
        var callNo = 0
        var turn = turnStart
        // ★ 这一段已经跑了几轮（判「到上限」用 —— 只数**这一段**，不数整段对话）
        var ran = 0
        try {
            while (true) {
                // ★★ 2026-12-06：这一段跑满 ⇒ 抛**事实事件**（✗ 不发 AssistantDone —— 那句话不是模型说的）
                if (hitLimit(ran, maxRounds)) {
                    onEvent(AgentEvent.TurnLimit(maxRounds))
                    return
                }
                turn++
                ran++
                // ★ 2026-10-17：被取消 ⇒ 在**下一轮开头**退出（不硬杀；本轮工具结果已经落库）
                // ★★ 2026-12-04：判据换成 [isCancelledNow] —— 父会话按停止 ⇒ 子代理也在这里停
                if (isCancelledNow()) {
                    // ★★ 2026-12-04：取消 = 自己的事件（不是 Failed）—— UI 只复位，不落库、不弹错
                    onEvent(AgentEvent.Cancelled)
                    return
                }
                // ★★ r218（乙-27）：进入「等模型」⇒ 抛事实事件（等待期阶段条的唯一依据）
                onEvent(AgentEvent.Thinking(turn))
                // ★★ r237（乙-48 · A6）：第 1 轮抛一次「本轮注入清单」（世界书命中 ＋ 记忆 ＋ 合计 token）
                if (turn == 1) runCatching { onEvent(AgentEvent.Context(contextLine())) }
                val reply = try {
                    // ★ 流式：每个 delta 立刻抛出去（UI 逐字上屏）
                    //   另打一条日志（tag=NephosStream）—— 这是「流式生效」的客观证据
                    // ★★ r240（乙-51 · A12）：思考段（reasoning_content）同样逐块抛 —— UI 折叠区跟着出
                    val c = api()
                    // ★★ 2026-12-04：**登记在跑的客户端** —— `cancel()` 要能立刻 `abort()` 它
                    //   （否则模型卡住不吐字时，取消只能等下一行/等 readTimeout）
                    activeApi = c
                    try {
                        c.chatStream(
                            view(), tools(),
                            onDelta = { d ->
                                android.util.Log.d("NephosStream", "chunk ${d.length}")
                                onEvent(AgentEvent.AssistantChunk(d))
                            },
                            onReasoning = { r ->
                                android.util.Log.d("NephosStream", "reasoning ${r.length}")
                                onEvent(AgentEvent.ReasoningChunk(r))
                            },
                            // ★★ r262：推理档接上请求侧（会话覆盖 → 全局默认）
                            reasoningLevel = level(),
                            onNotice = { onEvent(AgentEvent.Notice(it)) },
                            // ★★ 2026-12-04：**断流重连** —— 重发之前先让 UI 把已上屏的那条气泡清空
                            //   （客户端那边同时把累积的正文/思考/工具分片清掉 —— 两边同口径，✗ 否则叠字）
                            onStreamReset = { onEvent(AgentEvent.AssistantReset) },
                            // ★★ 2026-12-04：**只有“本轮尚未产生任何工具调用”才能重发**。
                            //   工具调用分片只会在**读流途中**出现（引擎这一层看不到），所以真正的闸
                            //   在客户端里：这一发已收到 tool_calls 分片 ⇒ 不重连、按失败处理（✗ 重发会重复执行工具）。
                            //   引擎这层能把住的是：断流失败时**直接 throw**，✗ 不会走到下面的工具执行循环。
                            streamRetries = NetRetry.STREAM_RETRIES,
                            // ★★ 2026-12-04：**取消闸** —— 客户端在流循环里每读一行问一次；
                            //   true ⇒ 断开连接（resp.close()）并抛 [StreamCancelled]。
                            //   ★ 这是“按停止 = 真的断请求”那条链的引擎侧唯一出口。
                            isCancelled = { isCancelledNow() },
                        )
                    } finally {
                        // ★ 这一发结束了（成功/失败/取消都一样）⇒ 不留在跑的句柄（✗ 给下一次 abort 掐错对象）
                        activeApi = null
                    }
                } catch (e: StreamCancelled) {
                    // ★★ 2026-12-04：**按了停止** —— 请求已由客户端断开（它 finally 里 resp.close()）
                    //   · ✗ 不发 AssistantDone：半截内容不许被当成正常答案
                    //   · ✗ 不写 usage / 不落库：这一轮没有“完成”，按现状（半截不落库）
                    //   · ★ 发 [AgentEvent.Cancelled]（不是 Failed）⇒ UI 只复位，**连“已取消”记录也不留**
                    android.util.Log.i("NephosStream", "已取消 —— 本轮请求已断开，半截内容不落库")
                    onEvent(AgentEvent.Cancelled)
                    return
                } catch (e: Exception) {
                    onEvent(AgentEvent.Failed("模型调用失败：${e.message}"))
                    return
                }

                // ★ 转述标记只挂在**最终答案**那轮（中间轮带工具调用，不上标记）
                // ★★ r240（乙-51 · A12）：思考段一并带上 —— UI 定稿时把 reasoning 与正文一起落库；
                //   带思考段而 content 空（推理型模型把话全放思考里）也照样定稿 ⇒ ✗ 不丢思考段
                if (reply.content.isNotBlank() || reply.reasoning.isNotBlank()) {
                    onEvent(
                        AgentEvent.AssistantDone(
                            reply.content + if (reply.toolCalls.isEmpty()) visionNote else "",
                            reply.reasoning,
                            reply.items,
                        ),
                    )
                }

                // ★ P3：把本轮 usage 打日志 + 抛给 UI
                //   （★ 58 §三①：看"本轮新增的绝对 token 量"，不拿命中率百分比当指标）
                reply.usage?.let { u ->
                    callNo++
                    // ★ 记下本轮输入 token —— token 三条线 + 进度条都靠它 ✓（有一轮延迟，无妨 ✓）
                    HistoryCompressor.lastPromptTokens = u.prompt
                    val mdl = runCatching { resolvedModel() }.getOrDefault("")
                    val bar = runCatching { HistoryCompressor.progressLine(mdl) }.getOrNull()
                    val warn = runCatching { HistoryCompressor.warnLine(messages, mdl) }.getOrNull()
                    val autoNote = HistoryCompressor.lastAutoNote.also { HistoryCompressor.lastAutoNote = null }
                    val tail = (if (autoNote != null) "\n" + autoNote else "") +
                        (if (warn != null) "\n" + warn else "")
                    android.util.Log.i("NephosUsage", "第${callNo}次调用 " + u.line() +
                        (if (bar != null) "\n" + bar else "") + tail)
                    val line = "第${callNo}次调用 " + u.line() + tail
                    appCtx?.let {
                        val model = runCatching { resolvedModel() }.getOrNull()
                        val src = runCatching {
                            val ep = Prefs.resolveEndpoint(top.nephari.ModelRole.CHAT, model.orEmpty())
                            ep?.let { e -> top.nephari.data.ModelStore.sourceLabelFor(e.baseUrl) }.orEmpty()
                        }.getOrDefault("")
                        UsageStore.log(convId, callNo, u, model, src)
                    }
                    onEvent(AgentEvent.Usage(line))
                }

                if (reply.toolCalls.isEmpty()) {
                    if (reply.content.isNotBlank()) {
                        messages += ChatMsg(
                            "assistant", reply.content,
                            reasoning = reply.reasoning, responseItems = reply.items,
                        )
                    }
                    return
                }

                // 有工具调用：先落 assistant 消息，再逐个执行，把结果回填
                messages += ChatMsg(
                    "assistant", reply.content, reply.toolCalls,
                    reasoning = reply.reasoning, responseItems = reply.items,
                )

                // ★★ r193（乙-2）：工具在**聊天路径**上跑 —— 登记当前会话（宿主域判口要出确认卡时靠它）
                // ★★ 子代理（allowAsk=false）：**不设也不清**（⇐ 归主会话的 ASK 通道，子代理不碰）
                if (allowAsk) top.nephari.tools.AskBus.currentConvId = convId
                val pendings = ArrayList<top.nephari.tools.AskBus.Ask>()
                try {
                    for (call in reply.toolCalls) {
                        execTool(call, caps, onEvent)?.let { pendings += it }
                    }
                } finally {
                    if (allowAsk) top.nephari.tools.AskBus.currentConvId = null
                }
                // ★★ r193（乙-2）：有待确认的卡 ⇒ 卡已随 [AskBus.registerPending] 发出 + **本轮到此为止**
                //   （不阻塞：用户可先继续聊；答了/跳过了再由 resolveAsk 回填 + 续跑）
                if (pendings.isNotEmpty()) {
                    android.util.Log.i("NephosAsk", "已发 ${pendings.size} 张内联卡；本轮不阻塞，等用户「答 / 跳过」")
                    return
                }
            }
        } finally {
            // ★★ 2026-12-04：**这一轮跑完（含“按停止”提前返回）就把停止标志清掉**。
            //   为什么必须有：会话是**长期复用**的（ChatScreen 里 `remember(convId) { newSession() }`），
            //   而 `cancel()` 只是置 true —— 不清的话，按过一次停止之后这个会话**每条都回“已取消”**。
            //   ★ 放 finally 而不是开头清：开头清会把“还在收尾的老一轮”重新放活（它也在读同一个标志）。
            cancelled = false
            activeApi = null          // ★ 这一轮彻底结束 ⇒ 不留在跑的句柄
        }
    }

    /**
     * ★★ r193（乙-2）：跑**一次**工具调用（含「出内联卡」分支）。
     *   引擎的「模型轮」与验收钩子（[simulateToolCall]）**共用这一条** —— ✗ 别写两遍。
     * @return 非 null = 这张卡（已发出），本轮不阻塞
     */
    private fun execTool(
        call: ToolCall,
        caps: Caps,
        onEvent: (AgentEvent) -> Unit,
    ): top.nephari.tools.AskBus.Ask? {
        val arg = extractArg(call.argsJson)
        onEvent(AgentEvent.ToolStarted(call.name, arg, call.id))
        // ★ 工具埋点：不埋的话“某次调用为什么大”根本查不出来
        android.util.Log.i("NephosTool", "调用 ${call.name}(${arg.take(120)})")
        val text = ToolRegistry.runTool(call.name, call.argsJson, caps, convId, liveScope)
        android.util.Log.i("NephosTool", "返回 ${call.name} · ${text.length} 字")
        // ★★ r193（乙-2）：工具要求「出内联卡」⇒ **不阻塞**：
        //   把它当**临时输出**（如实：还没拿到答案）；本轮到此为止；卡留在消息流里。
        // ★★ 子代理（allowAsk=false）：**不解析** ASK（⇒ 不会出内联卡、也不会等用户）
        val pend = if (allowAsk) top.nephari.tools.AskBus.parse(text) else null
        if (pend != null) {
            val note = top.nephari.tools.AskBus.pendingNote(pend)
            android.util.Log.i(
                "NephosAsk",
                if (call.name == "local_ask") "内联卡（问用户）callId=${call.id} 问题数=${pend.questions.size}"
                else "内联卡（许可确认）callId=${call.id} action=${pend.action}",
            )
            onEvent(AgentEvent.ToolFinished(call.name, ExecTool.Result(arg, 0, note, false, 0), call.id))
            messages += ChatMsg("tool", note, toolCallId = call.id)
            pendingAsks += PendingAsk(call.id, pend)
            return top.nephari.tools.AskBus.registerPending(call.id, convId, pend)
        }
        // ★ 只有【写/改/删】才让记忆块失效 —— **只读的 memory_search 不算** ✗
        if (call.name == "memory_write" || call.name == "memory_update" || call.name == "memory_delete") invalidateDynamic()
        // ★★ 子代理（allowAsk=false）遇到「要用户当场确认」的工具：**如实说做不了**
        //   （✗ 把 `__NEPHARI_ASK_PENDING__{…}` 原文喂给子代理 —— 它读不懂，只会编个“已完成”）
        val finalText =
            if (!allowAsk && top.nephari.tools.AskBus.isPending(text))
                "该动作需要用户当场确认（许可=「每次问」）—— 子任务不能弹卡 ⇒ 这一步做不了。" +
                    "请如实说明这一点（✗ 不要假装拿到了结果）。"
            else text
        onEvent(AgentEvent.ToolFinished(call.name, ExecTool.Result(arg, 0, finalText, false, 0), call.id))
        // ★★ r174/r179：朗读工具 ⇒ **只 emit 事件、音频后台播**（不阻塞对话）
        if (top.nephari.tools.LocalTools.isTtsTool(call.name)) {
            val speak = ToolRegistry.extractArg(call.argsJson).trim()
            if (speak.isNotBlank()) onEvent(AgentEvent.Speak(speak))
        }
        messages += ChatMsg("tool", finalText, toolCallId = call.id)
        return null
    }

    /**
     * ★★ r193（乙-2）验收钩子：在**本会话**里模拟一次工具调用（走引擎同一条 [execTool]）——
     *   用来在没有模型的机器上造出「内联卡」现场。✗ 不是旁路：与模型调工具同一条执行路径。
     */
    fun simulateToolCall(callId: String, name: String, argsJson: String, onEvent: (AgentEvent) -> Unit): String {
        val caps = appCtx?.let { Executors.caps(it) }
            ?: Caps(ExecTier.BARE, canExec = false, sandbox = "none", canChroot = false, systemTools = false, files = false, kernelRO = false)
        top.nephari.tools.AskBus.currentConvId = convId
        return try {
            val a = execTool(ToolCall(callId, name, argsJson), caps, onEvent)
            if (a == null) "ok（无卡：普通工具，已执行）" else "ok（已出内联卡 callId=${a.callId}）"
        } finally {
            top.nephari.tools.AskBus.currentConvId = null
        }
    }

    /** ★★ r193（乙-2）：本会话的消息快照（验收要看「回填」真进了下一轮要发出去的内容） */
    fun dumpMessages(): String = messages.joinToString("\n") { "[${it.role}] " + it.content.take(300) }

    /**
     * ★★ r237（乙-48 · A6）：验收钩子 —— **模拟一轮并把引擎真正会发出的上下文回吐**。
     *   ★ 走的就是线上那条 [apiView]（✗ 不旁路）⇒ 「确实注入」的证据是真路径。
     *   ★ 用完**回滚**（✗ 不留痕）：只临时把本轮 user 消息挂上、算完就摘。
     * @return 每行 = `[role] content`（截断），含 system（世界书在前/后）＋ user（记忆挂在上面）
     */
    fun previewContext(userText: String): String {
        val added = userText.isNotBlank()
        val prev = worldInj
        if (added) messages += ChatMsg("user", userText)
        return try {
            refreshWorldInfo()
            val view = apiView()
            view.joinToString("\n---\n") { "[${it.role}] " + it.content.take(3000) }
        } finally {
            if (added && messages.lastOrNull()?.role == "user" && messages.last().content == userText) {
                messages.removeAt(messages.size - 1)
            }
            // ★ 保留本轮算出的注入态（供 contextLine/worldInfoText 读）—— 没算出来则回滚到之前
            if (worldInj == null) worldInj = prev
        }
    }

    /** ★★ r210（乙-19）：本会话 system 原文（验收要看「用户档案常驻摘要真进 prompt」） */
    fun systemText(): String = messages.firstOrNull { it.role == "system" }?.content.orEmpty()

    /**
     * ★★ r193（乙-2）· **答卷 / 跳过 ⇒ 回填 + 续跑**（`onToolAnswer(callId, answer)`）。
     *
     * @param callId 哪张卡（= 那次工具调用 id）
     * @param choice ① 问用户：`""`+答案 JSON（`{"answers":{…},"unanswered":[…]}`；全没填同跳过）；`"__SKIP__"` = 跳过
     *               ② 许可确认：`"allow"` / `"skip"`
     * $ 返回：真正回填给模型的**工具输出文本**（供汇报/日志）
     */
    fun resolveAsk(callId: String, choice: String, onEvent: (AgentEvent) -> Unit): String {
        // ★ 待确认内容从【全局注册表】取（引擎与钩子共用这一份）——找不到 ⇒ 不是待确认的卡
        val pg = top.nephari.tools.AskBus.takePending(callId) ?: return "（没有待确认的卡：$callId）"
        pendingAsks.removeAll { it.callId == callId }

        val text = when (pg.kind) {
            top.nephari.tools.AskBus.Kind.QUESTION -> {
                // ★★ r200：「提交」语义 —— 填了的=答、没填的=跳过。
                //   · 跳过 / 全没填（`answers` 无一个非空值）⇒ **如实「没拿到答案」**（✗ 不编、✗ 不默认第一项）
                //   · 其余 ⇒ 原样回填 `{"answers":{…},"unanswered":[…]}`（下一轮模型看到）
                val allEmpty = runCatching {
                    val a = org.json.JSONObject(choice).optJSONObject("answers")
                    a == null || a.keys().asSequence().none { a.optString(it).isNotBlank() }
                }.getOrDefault(false)
                if (choice == SKIP || choice == top.nephari.tools.AskBus.SKIP_CHOICE || allEmpty)
                    top.nephari.tools.AskBus.NO_ANSWER
                else choice
            }
            top.nephari.tools.AskBus.Kind.PERMISSION -> {
                val ctx = appCtx ?: return "（App 未初始化）"
                // ★ 答卷落乙-1 口径：允许 ⇒ 用模拟答案过判口（ASK_ALLOWED ⇒ `Perms.remember(...)` ＋ 执行）；
                //   跳过 ⇒ `ASK_SKIPPED`（如实不执行）。模拟答案只对**下一次** ASK 生效。
                val skipped = choice == SKIP || choice == top.nephari.tools.AskBus.SKIP_CHOICE
                if (skipped) top.nephari.exec.Perms.simSkip() else top.nephari.exec.Perms.simAllow()
                val o = top.nephari.exec.TierRouter.run(
                    ctx, pg.action, pg.payload,
                    top.nephari.exec.CapsTable.kindOf(pg.action), by = "ui",
                )
                android.util.Log.i("NephosAsk", "确认卡（${if (skipped) "跳过" else "允许"}）⇒ ok=${o.ok} tier=${o.tier?.id ?: "none"}｜${o.trace.take(200)}")
                if (o.ok) o.detail else "【你答了「${if (skipped) "跳过" else "允许"}」】" + o.detail
            }
        }

        // ① 把那条 tool 消息的**输出替换掉**（内存 + 库）—— 这就是「回填」
        val i = messages.indexOfLast { it.role == "tool" && it.toolCallId == callId }
        val mine = i >= 0   // 本会话真正跑过这次调用？
        if (mine) messages[i] = messages[i].copy(content = text)
        if (convId > 0) runCatching { top.nephari.data.ConversationRepo.updateToolResult(convId, callId, text) }
        top.nephari.tools.AskBus.markResolved(callId)
        onEvent(AgentEvent.AskResolved(callId, text))
        android.util.Log.i("NephosAsk", "回填（$callId）⇒ ${text.take(160)}")

        // ② 续跑：让模型**下一轮看到**（同一份「模型轮」，✗ 不另写一遍循环）
        //   ★ 只在本会话真跑过这次调用时才续跑（钩子造的卡 ⇒ 只收敛卡片，不拉模型）
        //   ★ 没配模型（base/key 空）⇒ 不续跑（回填已生效，下一条用户消息照样能看到；✗ 不报假错）
        // ★★ r318：key 空不等于没配模型 —— 「ChatGPT 登录」的连接本来就没有 key（token 在保险柜里）
        val hasModel = runCatching {
            val ep = top.nephari.Prefs.resolveEndpoint(top.nephari.ModelRole.CHAT)
            ep != null &&
                (ep.apiKey.isNotBlank() || top.nephari.data.ModelStore.hasLoginCredential(ep.baseUrl))
        }.getOrDefault(false)
        if (!mine || busy || !hasModel) return text
        busy = true
        try {
            val caps = appCtx?.let { Executors.caps(it) }
                ?: Caps(ExecTier.BARE, canExec = false, sandbox = "none", canChroot = false, systemTools = false, files = false, kernelRO = false)
            runTurns(caps, null, "", onEvent)
        } finally {
            busy = false
        }
        return text
    }

    /** 待确认的卡（本会话）—— 与 [top.nephari.tools.AskBus] 的全局注册表同步（后者为准） */
    class PendingAsk(val callId: String, val pend: top.nephari.tools.AskBus.Pending)
    private val pendingAsks = java.util.concurrent.CopyOnWriteArrayList<PendingAsk>()
    /** UI 重开会话时补挂「卡还在」的状态 */
    fun pendingAsksNow(): List<PendingAsk> = pendingAsks.toList()

    private fun extractArg(argsJson: String): String = try {
        val o = org.json.JSONObject(argsJson)
        when {
            o.has("cmd") -> o.optString("cmd")
            o.has("arg") -> o.optString("arg")
            else -> argsJson
        }
    } catch (_: Exception) { argsJson }

    private fun extractCommand(argsJson: String): String = try {
        org.json.JSONObject(argsJson).optString("command", "").ifBlank { argsJson }
    } catch (_: Exception) { argsJson }

    companion object {
        const val MAX_TURNS = 6
        /**
         * ★★ 2026-12-06：**「这一段工具轮跑满了没有」** —— 纯函数（边界好测，见 `TurnLimitTest`）。
         *   · `ran` = 这一段**已经跑完**的轮数，`max` = 这一段的上限
         *   · 第 5 轮跑完 / 上限 6 ⇒ false（还能再跑一轮）· 第 6 轮跑完 ⇒ true（到顶，给「继续」）
         */
        internal fun hitLimit(ran: Int, max: Int): Boolean = ran >= max
        /** ★★ r193（乙-2）：`resolveAsk` 的「跳过」取值（如实「没拿到答案」） */
        const val SKIP = "__SKIP__"
    }
}

/** 会话注册表：按 id 各自独立（不共享通道） */
object AgentEngine {
    /** 接 App 上下文（用来按档取 caps —— 工具注册要按它能干什么） */
    fun init(ctx: Context) { appCtx = ctx }

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, AgentSession>()

    fun session(id: String): AgentSession = sessions.getOrPut(id) { AgentSession(id) }

    /** 新会话（清空上下文）；★ G2：带上 convId ⇒ 会话级模型覆盖才知道自己是哪条会话 */
    fun newSession(oldId: String? = null, convId: Long = 0): AgentSession {
        oldId?.let { sessions.remove(it) }
        return session("s" + System.currentTimeMillis()).also { it.convId = convId }
    }

    /** ★★ r193（乙-2）：按**会话号**取一个稳定会话（验收钩子/回填要用同一条） */
    fun sessionForConv(convId: Long): AgentSession =
        sessions.getOrPut("conv-$convId") { AgentSession("conv-$convId", convId) }
}
