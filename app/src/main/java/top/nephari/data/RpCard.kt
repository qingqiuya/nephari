package top.nephari.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 角色扮演卡（2026-12-05，助手）。
 *
 * 只做「酒馆卡里那些**聊天时真的会用到的字段**」的存取：
 *  - `first_mes` / `alternate_greetings` → 新会话的第一条 assistant 消息
 *  - `mes_example` → system 里的口吻参考（不逐条塞消息，避免角色错位）
 *  - `post_history_instructions` → system **最后**一段（后置指令优先）
 *  - `character_book` → 原样保真存着；导入人格时由 `CardWorldBook` 转成**只挂这个人格**的世界书
 *
 * 存在现成的 `personas.extras` 里（键 `tavern_card`），**不动数据库 schema**；
 * 其它 `extras` 键（外部包导入的原始 JSON）原样保留。
 */
data class RpCard(
    val spec: String = "",
    val firstMes: String = "",
    val alternateGreetings: List<String> = emptyList(),
    val mesExample: String = "",
    val postHistory: String = "",
    val characterBook: String? = null,
) {
    val present: Boolean
        get() = firstMes.isNotBlank() || alternateGreetings.any { it.isNotBlank() } ||
            mesExample.isNotBlank() || postHistory.isNotBlank() || !characterBook.isNullOrBlank()

    /** 新会话的开场白：优先 `first_mes`，没有再取第一个备选。 */
    fun opener(): String? {
        val first = firstMes.trim().substringBefore("<START>").trim()
        if (first.isNotBlank()) return first
        return alternateGreetings.asSequence()
            .map { it.trim().substringBefore("<START>").trim() }
            .firstOrNull { it.isNotBlank() }
    }

    /**
     * 追加到 system 的参考段。**只放示例与后置指令**；角色设定本身在 persona 的提示词里。
     * 截断是防一张卡几万字把上下文吃光 —— 卡片原文仍完整留在 extras 里。
     */
    fun addendum(charName: String, userName: String): String {
        val char = charName.ifBlank { "角色" }
        val user = userName.ifBlank { "你" }
        val parts = ArrayList<String>(2)
        if (mesExample.isNotBlank()) {
            parts += "【角色对话示例（只学口吻、称呼和关系；不要复述示例本身）】\n" +
                render(mesExample.take(MAX_EXAMPLE), char, user)
        }
        if (postHistory.isNotBlank()) {
            parts += "【本轮必须遵守的角色要求】\n" +
                render(postHistory.take(MAX_POST), char, user)
        }
        return parts.joinToString("\n\n")
    }

    companion object {
        const val KEY = "tavern_card"
        const val MAX_EXAMPLE = 8_000
        const val MAX_POST = 2_000

        private val CHAR_TOKEN = Regex("\\{\\{\\s*char\\s*\\}\\}|<char>|<BOT>", RegexOption.IGNORE_CASE)
        private val USER_TOKEN = Regex("\\{\\{\\s*user\\s*\\}\\}|<user>|<USER>", RegexOption.IGNORE_CASE)

        fun fromPersona(p: Persona?): RpCard? = fromExtras(p?.extras)

        fun fromExtras(extras: String?): RpCard? {
            if (extras.isNullOrBlank()) return null
            val root = runCatching { JSONObject(extras) }.getOrNull() ?: return null
            val o = root.optJSONObject(KEY) ?: root.takeIf {
                it.has("first_mes") || it.has("mes_example") || it.has("post_history_instructions")
            } ?: return null
            val alts = o.optJSONArray("alternate_greetings")?.let { a ->
                (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { it.isNotBlank() } }
            } ?: emptyList()
            val card = RpCard(
                spec = o.optString("spec", ""),
                firstMes = o.optString("first_mes", ""),
                alternateGreetings = alts,
                mesExample = o.optString("mes_example", ""),
                postHistory = o.optString("post_history_instructions", ""),
                characterBook = o.opt("character_book")
                    ?.takeIf { it != JSONObject.NULL }?.toString(),
            )
            return card.takeIf { it.present }
        }

        /** 把卡片字段合进 extras，保留别的键（外部原始 JSON 不动）。 */
        fun mergeExtras(existing: String?, card: RpCard): String {
            val root = runCatching { JSONObject(existing ?: "{}") }.getOrNull()
                ?: JSONObject().put("legacy_extras", existing ?: "")
            val o = JSONObject().apply {
                put("spec", card.spec)
                put("first_mes", card.firstMes)
                put("alternate_greetings", JSONArray().apply {
                    card.alternateGreetings.filter { it.isNotBlank() }.forEach { put(it) }
                })
                put("mes_example", card.mesExample)
                put("post_history_instructions", card.postHistory)
                val book = card.characterBook?.let { runCatching { JSONObject(it) }.getOrNull() }
                put("character_book", book ?: JSONObject.NULL)
            }
            root.put(KEY, o)
            return root.toString()
        }

        /** 只删卡片字段，别把外部包的 extras 一起清掉。 */
        fun withoutCard(existing: String?): String {
            val root = runCatching { JSONObject(existing ?: "{}") }.getOrNull() ?: return ""
            root.remove(KEY)
            return if (root.length() == 0) "" else root.toString()
        }

        fun render(text: String, charName: String, userName: String): String =
            text.replace(CHAR_TOKEN, charName.ifBlank { "角色" })
                .replace(USER_TOKEN, userName.ifBlank { "你" })
    }
}
