package top.nephari.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★ 2026-12-05：**人格级正则替换**（作者「做呗」）。
 *
 * 解决的是"提示词管不住模型的习惯"：你说别加"好的"，它下一句还是加。
 * 正则是硬性后处理，不靠模型配合。
 *
 * 三个口径（定的）：
 *   · `DISPLAY`   —— **只改显示**：屏幕上看不到那段，复制/导出/模型下一轮仍是原文（最安全）；
 *   · `USER_INPUT` —— 改**你发出去的内容**：你打"她"，模型收到"林小满"（显示仍是你打的）；
 *   · ✗ **不改助手的落库内容**（`visualOnly=false + ASSISTANT` 组合）——
 *     那会让"模型到底说了什么"不可追溯，调试和导出都会怀疑人生。导入时**降级成 DISPLAY**。
 *
 * 性能：流式每个 chunk 都会走一遍，所以编译结果**必须缓存**（[compile]），
 * 正则写错也只编译失败一次（失败结果同样缓存，`apply` 里静默跳过、原文照出）。
 */
data class PersonaRegex(
    val name: String = "",
    val enabled: Boolean = true,
    val find: String = "",
    val replace: String = "",
    val scope: Scope = Scope.DISPLAY,
) {
    enum class Scope {
        /** 只改显示 */
        DISPLAY,

        /** 改发给模型的用户输入 */
        USER_INPUT,
    }
}

object RegexRules {

    /** pattern → 编译结果（null = 编译失败，也缓存，避免每帧重试） */
    private val cache = HashMap<String, Regex?>()
    private const val CACHE_MAX = 200

    /** 编译并缓存（并发下最坏是重复编译一次，不致命） */
    fun compile(pattern: String): Regex? {
        if (pattern.isEmpty()) return null
        cache[pattern]?.let { return it }
        val r = runCatching { Regex(pattern) }.getOrNull()
        if (cache.size > CACHE_MAX) cache.clear()
        cache[pattern] = r
        return r
    }

    /** 按顺序应用 [scope] 那批规则；单条写错不影响其它条、也不影响原文 */
    fun apply(text: String, rules: List<PersonaRegex>, scope: PersonaRegex.Scope): String {
        if (text.isEmpty() || rules.isEmpty()) return text
        var out = text
        rules.forEach { rule ->
            if (!rule.enabled || rule.scope != scope || rule.find.isEmpty()) return@forEach
            val re = compile(rule.find) ?: return@forEach
            out = runCatching { re.replace(out, rule.replace) }.getOrDefault(out)
        }
        return out
    }

    /** 测试按钮用：返回 `改前 / 改后`，写错正则如实说（✗ 不静默） */
    fun test(rules: List<PersonaRegex>, text: String, scope: PersonaRegex.Scope): Pair<String, String> {
        var out = text
        rules.forEach { rule ->
            if (!rule.enabled || rule.scope != scope || rule.find.isEmpty()) return@forEach
            val re = compile(rule.find) ?: return@forEach
            out = runCatching { re.replace(out, rule.replace) }.getOrDefault(out)
        }
        return text to out
    }

    // ───────────────────── 存储（sp JSON）／导入（外部包的 extras） ─────────────────────

    fun toJson(list: List<PersonaRegex>): String = JSONArray().apply {
        list.forEach { r ->
            put(
                JSONObject().apply {
                    put("name", r.name)
                    put("enabled", r.enabled)
                    put("find", r.find)
                    put("replace", r.replace)
                    put("scope", if (r.scope == PersonaRegex.Scope.USER_INPUT) "USER_INPUT" else "DISPLAY")
                },
            )
        }
    }.toString()

    fun parse(json: String): List<PersonaRegex> {
        if (json.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val find = o.optString("find")
            if (find.isEmpty()) return@mapNotNull null
            PersonaRegex(
                name = o.optString("name"),
                enabled = o.optBoolean("enabled", true),
                find = find,
                replace = o.optString("replace"),
                scope = if (o.optString("scope") == "USER_INPUT") PersonaRegex.Scope.USER_INPUT
                else PersonaRegex.Scope.DISPLAY,
            )
        }
    }

    /**
     * 从外部包的 `assistants.regexes` 读（`extras` 里保真存的那份）。
     *
     * 映射：`visualOnly=true` ⇒ DISPLAY；`visualOnly=false` 且 affectingScope 含 `USER` ⇒ USER_INPUT；
     * 其余（含 `ASSISTANT` 且非 visualOnly）⇒ **降级成 DISPLAY**（我们不改落库内容）。
     */
    fun fromExtras(extras: String): List<PersonaRegex> {
        if (extras.isBlank()) return emptyList()
        val root = runCatching { JSONObject(extras) }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("regexes") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val find = o.optString("findRegex").ifBlank { o.optString("find") }
            if (find.isEmpty()) return@mapNotNull null
            val visual = o.optBoolean("visualOnly", false)
            val scopes = o.optJSONArray("affectingScope")?.let { a ->
                (0 until a.length()).mapNotNull { j -> a.optString(j).takeIf { it.isNotBlank() } }
            }.orEmpty()
            val scope = when {
                visual -> PersonaRegex.Scope.DISPLAY
                scopes.any { it.equals("USER", true) } -> PersonaRegex.Scope.USER_INPUT
                else -> PersonaRegex.Scope.DISPLAY   // ASSISTANT 且非 visualOnly ⇒ 降级
            }
            PersonaRegex(
                name = o.optString("name").ifBlank { "导入的规则" },
                enabled = o.optBoolean("enabled", true),
                find = find,
                replace = o.optString("replaceString").ifBlank { o.optString("replace") },
                scope = scope,
            )
        }
    }
}
