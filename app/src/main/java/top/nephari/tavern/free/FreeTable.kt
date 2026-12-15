package top.nephari.tavern.free

import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★ 2026-12-05：**纯桌面**（作者定调）
 *
 * 「狼人杀只是场景之一，不用固定角色，只提供功能；规则和工具交给人或者模型。」
 * 所以这里**没有阵营/角色/技能/胜负判定** —— 一张桌子只提供这些功能：
 *   · 若干座位（一个是你，其余可以是 AI）
 *   · 一条公开记录（谁说了什么）+ 密谈（只进特定座位）
 *   · 「下一拍」：按座位顺序让每个 AI 座位各说一次；可选一个 AI 主持人先推进一下
 *   · 存档 / 续局（每说一句落一行，进程被杀最多丢当前这句）
 *
 * 规则（谁是狼、谁死了、投谁）**不在这里判** —— 它们由桌上的人/AI 在发言里说定。
 * 这一层只负责：记住发生了什么、把上下文按座位切开喂给模型、别让 A 的密谈进到 B 的眼里。
 */
enum class HostMode(val label: String) {
    NONE("不设主持（我推进）"),
    AI("AI 主持（叙述/推进/结算由它说）"),
}

/** 一个座位：名字 + 一句话设定 + 是不是 AI（你的座位恒为 false） */
data class TableSeat(
    val name: String = "",
    val brief: String = "",
    val ai: Boolean = true,
    /**
     * ★★ 2026-12-05：**阵营**只是「一个频道标签」，不是规则。
     *   填了同一段文字的座位共用一个频道（阵营聊天）—— 引擎不判谁属于谁、也不判同阵营能不能互相攻击。
     *   留空 = 没有阵营频道。
     */
    val faction: String = "",
) {
    fun display(index: Int): String = name.trim().ifEmpty { "${index + 1} 号位" }
}

data class TableConfig(
    /** 桌名（自己认得出就行） */
    val title: String = "",
    /** 公共设定：世界、场合（写多少算多少，不写也能玩） */
    val premise: String = "",
    /**
     * ★★ 2026-12-05：**本桌规则** —— 台本交给裁判，裁判定规则。
     *   这里写多少算多少（"夜里死的人天亮才公布""投票平票重投"…），裁判也可以中途现加（[LineKind.RULE]）。
     *   ★ 引擎不解析它、更不执行它；它只是喂给裁判/座位的一段公共文字。
     */
    val rules: String = "",
    val seats: List<TableSeat> = List(6) { TableSeat() },
    /** 你坐哪（0 起） */
    val mySeat: Int = 0,
    val hostMode: HostMode = HostMode.AI,
    /**
     * ★★ 2026-12-05：**开启阵营聊天** —— 每一拍让同阵营的 AI 先在自己的频道里说一句（模仿"夜里商量"）。
     *   关掉 ⇒ 阵营频道仍然可以手动发（我发一句，同阵营 AI 私下回），只是不自动开口。
     */
    val factionChat: Boolean = false,
) {
    fun valid(): String? = when {
        title.isBlank() -> "桌名还没填"
        premise.isBlank() -> "公共设定还没填（哪怕一句「我们在哪、要干什么」）"
        seats.size !in 2..8 -> "座位数要在 2~8 之间"
        mySeat !in seats.indices -> "你的座位号不在范围里"
        seats.indices.count { it != mySeat && seats[it].ai } == 0 -> "至少留一个 AI 座位，不然没人陪你玩"
        seats.indices.any { it != mySeat && seats[it].ai && seats[it].name.isBlank() } ->
            "AI 座位都要有名字（不然它不知道自己是谁）"
        else -> null
    }

    fun seatName(i: Int): String = seats.getOrNull(i)?.display(i) ?: "${i + 1} 号位"
}

enum class LineKind { SPEECH, WHISPER, FACTION, HOST, RULE, SYSTEM, ACTION }

/**
 * 桌上的一句话。
 * @param speaker 座位号；-1 = 主持/系统
 * @param target  密谈对象（[LineKind.WHISPER] 才有意义；-1 = 不是密谈）
 */
data class TableLine(
    val seq: Long,
    val round: Int,
    val kind: LineKind,
    val speaker: Int,
    val text: String,
    val target: Int = -1,
    /** [LineKind.FACTION] 用的频道名（= 座位上的阵营字符串原样） */
    val faction: String = "",
)

/**
 * 一局桌面的落盘：配置 + 日志。纯函数，单测直接打。
 * ★ **不存任何"状态"**（谁活着、谁赢）—— 那些在发言里，不在这一层。
 */
object FreeTableJson {

    fun encodeConfig(c: TableConfig): String = JSONObject().apply {
        put("title", c.title)
        put("premise", c.premise)
        put("rules", c.rules)
        put("mySeat", c.mySeat)
        put("hostMode", c.hostMode.name)
        put("factionChat", c.factionChat)
        put("seats", JSONArray().apply {
            c.seats.forEach { s ->
                put(JSONObject().apply {
                    put("name", s.name)
                    put("brief", s.brief)
                    put("ai", s.ai)
                    put("faction", s.faction)
                })
            }
        })
    }.toString()

    fun decodeConfig(raw: String?): TableConfig? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val arr = o.optJSONArray("seats") ?: return null
        val seats = (0 until arr.length()).mapNotNull { i ->
            val s = arr.optJSONObject(i) ?: return@mapNotNull null
            TableSeat(
                name = s.optString("name", "").trim(),
                brief = s.optString("brief", "").trim(),
                ai = s.optBoolean("ai", true),
                faction = s.optString("faction", "").trim(),
            )
        }
        if (seats.size != arr.length()) return null
        val hostMode = runCatching {
            HostMode.valueOf(o.optString("hostMode", HostMode.AI.name).uppercase())
        }.getOrDefault(HostMode.AI)
        return TableConfig(
            title = o.optString("title", "").trim(),
            premise = o.optString("premise", "").trim(),
            rules = o.optString("rules", "").trim(),
            seats = seats,
            mySeat = o.optInt("mySeat", 0),
            hostMode = hostMode,
            factionChat = o.optBoolean("factionChat", false),
        )
    }

    fun encodeLine(l: TableLine): String = JSONObject().apply {
        put("seq", l.seq)
        put("round", l.round)
        put("kind", l.kind.name)
        put("speaker", l.speaker)
        put("target", l.target)
        put("faction", l.faction)
        put("text", l.text)
    }.toString()

    /** 坏行/半行 ⇒ null（读侧整行丢弃，不猜） */
    fun decodeLine(raw: String?): TableLine? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val kind = runCatching { LineKind.valueOf(o.optString("kind").uppercase()) }.getOrNull() ?: return null
        val body = o.optString("text", "").trim()
        if (body.isEmpty()) return null
        return TableLine(
            seq = o.optLong("seq", 0L),
            round = o.optInt("round", 1),
            kind = kind,
            speaker = o.optInt("speaker", -1),
            text = body,
            target = o.optInt("target", -1),
            faction = o.optString("faction", "").trim(),
        )
    }

    /** 读取（坏行丢弃；seq 重排 —— 文件就是唯一的真值） */
    fun decodeLog(raw: String?): List<TableLine> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyList()
        var seq = 0L
        return text.lineSequence()
            .mapNotNull { decodeLine(it) }
            .map { seq += 1; it.copy(seq = seq) }
            .toList()
    }
}

/**
 * 喂给某个座位的上下文（纯函数，单测直接打）。
 *
 * 三条硬边界：
 *   · **只给这个座位该看到的**：公开的 everyone 都看；[TableLine.WHISPER] 只有「发的人 / 收的人」看得到
 *   · 主持人的话所有人都看得到（[LineKind.HOST]）
 *   · 最近 [limit] 条（默认 40）—— 桌上聊久了也不能把上下文撑爆
 */
fun visibleLines(config: TableConfig, lines: List<TableLine>, seat: Int, limit: Int = 40): List<TableLine> =
    lines.asSequence()
        .filter { l ->
            when (l.kind) {
                LineKind.WHISPER -> l.speaker == seat || l.target == seat
                // 阵营频道：同阵营的人（+ 说话人自己）看得到；别的座位看不到
                LineKind.FACTION -> l.faction.isNotBlank() &&
                    (l.speaker == seat || seatFaction(config, seat) == l.faction)
                else -> true
            }
        }
        .toList()
        .takeLast(limit)

/** 一句人话：「2 号位（阿七）：……」/「3 号位 密谈 5 号位：……」 */
fun renderLine(config: TableConfig, l: TableLine): String = when (l.kind) {
    LineKind.SYSTEM -> "〔系统〕${l.text}"
    LineKind.HOST -> "〔主持〕${l.text}"
    LineKind.ACTION -> "〔${config.seatName(l.speaker)}的动作〕${l.text}"
    LineKind.WHISPER ->
        if (l.speaker < 0) "〔密谈〕→ ${config.seatName(l.target)}：${l.text}"
        else "${config.seatName(l.speaker)}（密谈给 ${config.seatName(l.target)}）：${l.text}"
    LineKind.RULE -> "〔规则〕${l.text}"
    LineKind.FACTION -> "〔阵营·${l.faction}〕${config.seatName(l.speaker)}：${l.text}"
    LineKind.SPEECH -> "${config.seatName(l.speaker)}：${l.text}"
}

/** 某个座位属于哪个阵营（空 = 没有） */
fun seatFaction(config: TableConfig, seat: Int): String =
    config.seats.getOrNull(seat)?.faction?.trim().orEmpty()

/** 某阵营的成员座位（按座位号） */
fun factionMembers(config: TableConfig, faction: String): List<Int> {
    val f = faction.trim()
    return if (f.isEmpty()) emptyList() else config.seats.indices.filter { seatFaction(config, it) == f }
}

/** 某个座位发言时的 system 提示词（纯函数） */
fun seatSystem(config: TableConfig, seat: Int): String {
    val me = config.seats[seat]
    return buildString {
        append("你在一个多人桌面场景里扮演「${me.display(seat)}」。")
        me.brief.trim().takeIf { it.isNotEmpty() }?.let { append("你的设定：$it。") }
        append(
            "只输出这个角色此刻要说的话（1~3 句，口语，别写成旁白/解释/小标题）；" +
                "不得替别人发言，不得描述自己以外的人的心理活动；不知道的事就说不知道。"
        )
    }
}

/** 某个座位发言时的 user 内容（公共设定 + 它看得到的记录 + 这次轮到它） */
fun seatUser(config: TableConfig, seat: Int, lines: List<TableLine>, limit: Int = 40): String = buildString {
    appendLine("【场景】${config.premise}")
    config.rules.trim().takeIf { it.isNotEmpty() }?.let { appendLine("【本桌规则】$it") }
    appendLine("【在场】" + config.seats.indices.joinToString("、") { config.seatName(it) + if (it == config.mySeat) "（真人）" else "" })
    seatFaction(config, seat).takeIf { it.isNotEmpty() }?.let { f ->
        appendLine("【你的阵营】$f（同阵营：${factionMembers(config, f).joinToString("、") { config.seatName(it) }}）")
        appendLine("（阵营频道只有你们几个人看得到；要不要用它、说不说真话，由你决定。）")
    }
    val seen = visibleLines(config, lines, seat, limit)
    if (seen.isEmpty()) {
        appendLine("【记录】还没有人说话。")
    } else {
        appendLine("【记录】")
        seen.forEach { appendLine(renderLine(config, it)) }
    }
    appendLine("【轮到你】你是「${config.seatName(seat)}」。直接给一段发言。")
}

/**
 * 裁判/主持人的提示词（纯函数）。
 *
 * ★★ 2026-12-05 改口径（作者「台本交给裁判，裁判根据需要制定规则」）：
 *   裁判**可以**定规则、判结果、宣布阶段；唯一不许的是替玩家说话。
 *   之前那句「不编造规则」是反的 —— 规则就该由裁判现定。
 */
fun hostSystem(): String = "你是这张桌子的裁判兼主持：负责叙述局势、宣布/解释规则、判定桌上动作的结果、" +
    "按需要推进阶段。规则可以按本桌需求和当前局面现场制定，但要说出来、对所有人一致。" +
    "唯一不许的：替任何玩家/角色发言、替他们做决定。输出 1~4 句。"

fun hostUser(config: TableConfig, lines: List<TableLine>, round: Int, limit: Int = 40): String = buildString {
    appendLine("【场景】${config.premise}")
    if (config.rules.isNotBlank()) appendLine("【裁判规则（开局定的）】${config.rules.trim()}")
    lines.filter { it.kind == LineKind.RULE }.takeLast(6).forEach { appendLine("【裁判规则（中途加的）】${it.text}") }
    appendLine("【第 $round 拍】")
    val seen = lines.takeLast(limit)
    if (seen.isEmpty()) appendLine("【记录】开局。") else {
        appendLine("【记录】")
        seen.forEach { appendLine(renderLine(config, it)) }
    }
    appendLine("【任务】推进这一拍：可以叙述、宣布或补充规则、判定刚才动作的结果；需要谁表态就点名。不要替任何人说话。")
}
