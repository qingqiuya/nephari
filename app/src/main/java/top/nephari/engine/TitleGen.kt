package top.nephari.engine

import top.nephari.ModelRole
import top.nephari.Prefs

/**
 * 会话标题自动生成
 *
 * 2026-12-05 **重写**：弃用旧的英文提示词模板
 * （`DEFAULT_TITLE_PROMPT` 那套：往英文模板里硬塞 `{locale}`，模型经常吐机翻英文，
 *  或者「关于…的讨论」「代码编写咨询」这类假大空套话，且「≤10 字符」对中文偏紧）。
 *
 * 现在四条硬法则（写进 system，不再注入 locale）：
 *   ① 直击核心主题 —— 具体实体 + 核心动作，像极客笔记标题
 *   ② 严禁废话模板 —— 不带「关于 / 讨论 / 咨询 / 请帮我 / 分析」等空壳
 *   ③ 长度精炼 —— 中文 4~9 字，英文 2~4 词
 *   ④ 语言一致、纯净输出 —— 跟用户语言走，只给标题本体，无引号标点前缀
 *
 * 保留的工程口径（这部分是对的，不动）：
 *   · 只在标题还是默认值时触发一次（见 `ChatScreen.maybeAutoTitle`）
 *   · 只喂**最近 4 条**、每条截 500 字（省钱、也够定题）
 *   · 失败不报错 ⇒ 调用方退回本地截断（`ConversationRepo.fallbackTitle`）
 */
object TitleGen {

    /** 兜底截断上限（字符数，按码点算）；正常应由 prompt 的 4~9 字约束，这里只防跑飞 */
    private const val MAX_CHARS = 15
    private const val FEED_MSGS = 4       // 只喂最近 4 条
    private const val FEED_CHARS = 500    // 每条截 500 字

    /** system 指令（规则），对话正文单独作为 user 消息，见 [generate] */
    private val RULES = """
        你是会话标题编辑：为下面这段用户与 AI 的对话起一个精准、干净的标题。

        四条法则（必须全部遵守）：
        1. 直击核心主题：抓具体业务实体 + 核心动作（产品名、技术栈、文件、错误现象、方案名都行），像极客的笔记标题。
           正例：X99双路系统选型 / Python协程并发排障 / Kotlin协程取消 / NAS磁盘告警
           反例：关于系统选型的讨论 / 代码编写咨询 / 请帮我分析一下 / 问题解答
        2. 严禁废话模板：不得出现「关于」「讨论」「咨询」「请帮我」「帮忙」「求助」「分析」「问题」「总结」「浅析」这类空壳词当前缀或后缀。
        3. 长度精炼自然：中文 4 到 9 个汉字；英文 2 到 4 个单词。宁可短，不要为凑字数加修饰。
        4. 语言一致、纯净输出：跟用户消息的主要语言一致（用户说中文就写中文，不要翻译成英文，也不要中英混排）；只输出标题本体，不带任何引号、书名号、句号、冒号、逗号、编号或前缀符号，不带解释，不换行。

        只回复标题本体，不要任何解释或前后缀。
    """.trimIndent()

    /** 同步调用（**放 IO 线程**）；失败/空 → null，由调用方退回本地截断 */
    fun generate(history: List<ChatMsg>): String? = runCatching {
        val content = history.takeLast(FEED_MSGS).joinToString("\n\n") { brief(it) }
        if (content.isBlank()) return null

        val ep = Prefs.endpointFor(ModelRole.FAST) ?: Prefs.endpointFor(ModelRole.CHAT) ?: return null
        // ★★ r318：走 ChatApiFactory（ChatGPT 登录的连接 ⇒ responses 线）
        // ★★ 2026-12-05：传 Endpoint（别拆字段）；system 承载规则，user 只放对话内容
        sanitize(
            ChatApiFactory.of(ep)
                .chat(
                    listOf(
                        ChatMsg("system", RULES),
                        ChatMsg("user", "对话内容：\n<content>\n" + content + "\n</content>\n\n标题："),
                    ),
                    null,                                  // 不给 tools：标题生成不需要工具
                )
                .content,
        )
    }.getOrNull()?.takeIf { it.isNotBlank() }

    // ---- 清洗 / 截断（纯函数，单测直接调） ----

    /** 首尾一律剪掉的字符：各种引号、括号、标点、编号符号、空白 */
    private val EDGE_JUNK = charArrayOf(
        '"', '\'', '`', '“', '”', '‘', '’', '«', '»',
        '《', '》', '「', '」', '『', '』', '【', '】', '(', ')', '（', '）', '[', ']', '〔', '〕',
        '。', '，', '.', ',', '：', ':', '；', ';', '！', '!', '？', '?', '、', '·', '…',
        '~', '～', '-', '—', '_', '*', '#', '=', '+', ' ', '\t',
    )

    /** 开头的空壳词（② 严禁废话模板）—— 只在首/尾剪，不动正文里的同名字 */
    private val FILLER_PREFIX = listOf(
        "会话标题", "标题", "Title", "title",
        "关于", "有关", "针对", "讨论", "探讨", "咨询", "请问", "请帮我", "帮我", "帮忙", "求助",
        "分析", "浅析", "总结", "概述", "问题", "对话", "聊天记录",
    )

    private val FILLER_SUFFIX = listOf(
        "的讨论", "的咨询", "的分析", "的总结", "的对话", "的会话",
        "相关问题", "问题解答", "讨论", "咨询", "分析", "总结", "问题", "会话", "标题",
    )

    /** 模型有时会带「标题：」这类标签，连分隔符一起剪掉 */
    private val LABEL = Regex("^(会话标题|标题|Title|title)\\s*[:：\\-—]\\s*")

    private val FENCE = Regex("```[A-Za-z0-9_+#.-]*")

    /**
     * 把模型原始输出清成一条干净标题：
     * 换行/代码块 → 单空格，剪掉标签、叠了几层的引号与标点、首尾空壳词，
     * 最后按**码点**截到 [MAX_CHARS]（中文 9 字不会被砍，emoji 也不会劈开）。
     */
    internal fun sanitize(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""

        // ① 代码块围栏 / 反引号 / 各种空白 ⇒ 单个空格
        s = FENCE.replace(s, " ").replace("`", " ")
        s = s.replace(Regex("\\s+"), " ").trim()

        // ② 「标题：」标签
        s = LABEL.replace(s, "").trim()

        // ③ 首尾反复剪（引号里套引号、括号套标点都能剪干净）
        var guard = 0
        while (guard++ < 8) {
            val before = s
            s = s.trim { it in EDGE_JUNK }
            s = stripFiller(s)
            s = s.trim { it in EDGE_JUNK }
            if (s == before) break
        }

        // ④ 按码点截断（别把代理对劈成半个字符）
        if (s.codePointCount(0, s.length) > MAX_CHARS) {
            s = s.substring(0, s.offsetByCodePoints(0, MAX_CHARS))
        }
        return s.trim { it in EDGE_JUNK }
    }

    private fun stripFiller(src: String): String {
        var s = src
        var guard = 0
        while (guard++ < 4) {
            val before = s
            FILLER_PREFIX.firstOrNull { s.length > it.length && s.startsWith(it) }?.let {
                s = s.removePrefix(it).trim { c -> c in EDGE_JUNK || c == '的' }
            }
            FILLER_SUFFIX.firstOrNull { s.length > it.length && s.endsWith(it) }?.let {
                s = s.removeSuffix(it).trim { c -> c in EDGE_JUNK || c == '的' }
            }
            if (s == before) break
        }
        return s
    }

    private fun brief(m: ChatMsg): String = when (m.role) {
        "user" -> "user: " + m.content.replace('\n', ' ').take(FEED_CHARS)
        "assistant" -> "assistant: " + m.content.replace('\n', ' ').take(FEED_CHARS)
        "tool" -> "tool: " + m.content.replace('\n', ' ').take(200)
        else -> ""
    }
}
