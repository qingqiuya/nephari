package top.nephari.tavern.free

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import top.nephari.engine.ChatApi
import top.nephari.engine.ChatMsg
import java.util.concurrent.Executors

/**
 * 纯桌面的一局：座位 + 公开记录 + 密谈 + 「下一拍」。
 *
 * ★ 和原来的酒馆引擎最大的区别：**这里不判规则**。
 *   引擎（Kotlin 那份 Pack/Event/Replay）还留在仓库里，但这一页不用它 ——
 *   谁是狼、谁死了、投谁，都由桌上的人/AI 在发言里说定；本类只保证：
 *     ① 谁说了什么被记下来（落盘 + 续局）
 *     ② 每个 AI 座位只看到**它该看到的**（公开 + 与它有关的密谈）
 *     ③ 一次只跑一拍，失败就如实报，不伪造发言
 */
data class FreeTableState(
    val lines: List<TableLine> = emptyList(),
    val round: Int = 1,
    val busy: Boolean = false,
    val error: String = "",
)

class FreeTableSession(
    private val config: TableConfig,
    private val api: ChatApi?,
    private val journal: LineJournal?,
    private val resume: Boolean,
) {
    private val updates = MutableStateFlow(FreeTableState())
    val state: StateFlow<FreeTableState> = updates.asStateFlow()

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nephari-table").apply { isDaemon = true }
    }
    @Volatile private var closed = false

    fun start() = worker.execute {
        val loaded = if (resume) runCatching { journal?.readText() }.getOrNull() else null
        val lines = FreeTableJson.decodeLog(loaded).toMutableList()
        if (!resume) {
            runCatching { journal?.drop() }
        }
        val round = lines.maxOfOrNull { it.round } ?: 1
        updates.value = updates.value.copy(lines = lines.toList(), round = round)
        if (lines.isEmpty()) {
            append(LineKind.SYSTEM, -1, "开局：${config.title}")
        }
    }

    fun speak(text: String) = submit {
        val body = text.trim()
        if (body.isEmpty()) return@submit
        append(LineKind.SPEECH, config.mySeat, body)
    }

    /**
     * 我对某个座位说一句悄悄话：只记在「我 ↔ 它」之间；如果它是 AI，它会私下回一句。
     * ★ 回话也只进这条密谈线，不进公共记录 —— 桌上别的人（包括别的 AI）看不到。
     */
    fun whisper(target: Int, text: String) = submit {
        val body = text.trim()
        if (body.isEmpty() || target !in config.seats.indices || target == config.mySeat) return@submit
        append(LineKind.WHISPER, config.mySeat, body, target)
        val seat = config.seats[target]
        if (!seat.ai) return@submit
        val sys = seatSystem(config, target)
        val user = seatUser(config, target, updates.value.lines) +
            "\n【私下】${config.seatName(config.mySeat)} 刚刚只对你说了：$body\n" +
            "现在只回给这个人一句（1~2 句），别人看不到你的回答。"
        val reply = ask(sys, user) ?: run {
            append(LineKind.SYSTEM, -1, "「${config.seatName(target)}」没有回应（模型这一步失败），密谈只留下你那句。")
            return@submit
        }
        append(LineKind.WHISPER, target, reply, config.mySeat)
    }

    /**
     * 往**阵营频道**说一句：只有同阵营的人看得到；同阵营的 AI 会私下各回一句。
     * ★ 阵营只是标签，不判阵营之间能不能撒谎/背叛 —— 规则归桌上。
     */
    fun faction(text: String) = submit {
        val body = text.trim()
        val my = seatFaction(config, config.mySeat)
        if (body.isEmpty()) return@submit
        if (my.isEmpty()) {
            updates.value = updates.value.copy(error = "你还没有阵营：到「改桌面」里给自己填一个阵营，才有阵营频道。")
            return@submit
        }
        append(LineKind.FACTION, config.mySeat, body, faction = my)
        factionMembers(config, my)
            .filter { it != config.mySeat && config.seats[it].ai }
            .forEach { seat ->
                val user = seatUser(config, seat, updates.value.lines) +
                    "\n【阵营频道】${config.seatName(config.mySeat)} 在【$my】里说：$body\n" +
                    "现在只在阵营频道里回一句（1~2 句），桌上其他人看不到。"
                val reply = ask(seatSystem(config, seat), user)
                if (reply != null) append(LineKind.FACTION, seat, reply, faction = my)
            }
    }

    /**
     * 推进一拍：AI 主持先叙述（若设了），然后每个 AI 座位按顺序各说一次。
     * ★ 顺序是固定的（座位号从小到大，跳过你的座位和主持座位）—— 桌上谁先谁后由你定座位表决定。
     */
    fun nextBeat() = submit {
        val next = updates.value.round + 1
        updates.value = updates.value.copy(round = next)
        if (config.hostMode == HostMode.AI) {
            val reply = ask(hostSystem(), hostUser(config, updates.value.lines, next))
            if (reply != null) append(LineKind.HOST, -1, reply)
        }
        // ★ 阵营聊天开着 ⇒ 每个阵营（≥2 人）里的 AI 先在频道里各说一句（只有同阵营看得到）
        if (config.factionChat) {
            val factions = config.seats.indices.map { seatFaction(config, it) }.filter { it.isNotBlank() }.distinct()
            for (f in factions) {
                val members = factionMembers(config, f)
                if (members.size < 2) continue
                for (seat in members) {
                    if (closed) return@submit
                    if (seat == config.mySeat || !config.seats[seat].ai) continue
                    val user = seatUser(config, seat, updates.value.lines) +
                        "\n【阵营频道】现在是「$f」的内部时间；说一句只有同阵营听得到的话（1~2 句）。"
                    val reply = ask(seatSystem(config, seat), user)
                    if (reply != null) append(LineKind.FACTION, seat, reply, faction = f)
                }
            }
        }
        for (seat in config.seats.indices) {
            if (closed) return@submit
            if (seat == config.mySeat) continue
            val s = config.seats[seat]
            if (!s.ai) continue
            val reply = ask(seatSystem(config, seat), seatUser(config, seat, updates.value.lines))
            if (reply == null) {
                append(LineKind.SYSTEM, -1, "「${config.seatName(seat)}」这一拍没有作答（模型失败），跳过。")
            } else {
                append(LineKind.SPEECH, seat, reply)
            }
        }
    }

    /**
     * 以裁判/我的名义加一条**规则**（所有人都看得到，之后每一拍的提示词里都会带上）。
     * ★ 只有"写下来"这一步由 App 做；规则内容、怎么执行，全归桌上的人/裁判。
     */
    fun rule(text: String) = submit {
        val body = text.trim()
        if (body.isNotEmpty()) append(LineKind.RULE, config.mySeat, body)
    }

    /** 记一条"动作"：规则不归这一层判，桌上的动作就是一段文字（例：「3 号位掀了桌子」） */
    fun action(text: String) = submit {
        val body = text.trim()
        if (body.isNotEmpty()) append(LineKind.ACTION, config.mySeat, body)
    }

    fun close() {
        closed = true
        worker.shutdownNow()
    }

    // ---------------- 内部 ----------------

    private fun submit(block: () -> Unit) {
        if (closed) return
        updates.value = updates.value.copy(busy = true, error = "")
        worker.execute {
            try {
                block()
            } finally {
                if (!closed) updates.value = updates.value.copy(busy = false)
            }
        }
    }

    private fun append(kind: LineKind, speaker: Int, text: String, target: Int = -1, faction: String = "") {
        val cur = updates.value
        val line = TableLine(
            seq = (cur.lines.lastOrNull()?.seq ?: 0L) + 1,
            round = cur.round,
            kind = kind,
            speaker = speaker,
            text = text,
            target = target,
            faction = faction,
        )
        runCatching { journal?.appendLine(FreeTableJson.encodeLine(line)) }
        updates.value = cur.copy(lines = cur.lines + line)
    }

    /**
     * 问一次模型。失败 ⇒ null（**不伪造**任何发言；调用方决定怎么如实报）。
     * ★ 提示词/模型返回不写日志、不进 error 文本（只有一句人话）。
     */
    private fun ask(system: String, user: String): String? {
        val client = api ?: run {
            updates.value = updates.value.copy(error = "没有可用的主模型：先到「设置 → 模型」配好再让 AI 说话。")
            return null
        }
        return runCatching {
            client.chatStream(
                listOf(ChatMsg("system", system), ChatMsg("user", user)),
                null,
                onDelta = {},
            ).content.trim().ifBlank { null }
        }.getOrNull()
    }
}
