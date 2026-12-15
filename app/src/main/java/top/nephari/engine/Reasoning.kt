package top.nephari.engine

/**
 * ★★ r262（乙-69）：**推理档**（思维链）—— 枚举与请求侧映射。
 *
 * 病根（开工单已核）：r240 起**能收**（`reasoning_content` 解析 + 折叠区）**能显**，
 * 但**请求体里从来没带过任何推理参数** ⇒ 模型根本不吐思考 ⇒ 用户看不到。
 * 本条就把「档位」接到请求侧。
 *
 * 映射（两种线，按端点认）：
 *   · OpenAiCompat ⇒ `reasoning_effort`（值只发 OpenAI 认的 `low/medium/high`；
 *     `budget` 用不上，极高/最高按 `high` 发 —— ✗ 不塞不认的值）
 *   · Google/Gemini ⇒ `thinkingBudget`（int；0 = 关，-1 = 交给模型）
 *   · 认不出的端点 ⇒ [ReasoningWire.NONE] ⇒ **一个参数都不发**（如实，✗ 不假装）
 *
 * @param budget  Gemini `thinkingBudget`（毫直值；OFF=0 关 · AUTO=-1 自动）
 * @param effort  OpenAI `reasoning_effort` 的取值；null = 该档在 OpenAI 线**不发**
 */
enum class ReasoningLevel(val id: String, val label: String, val budget: Int, val effort: String?) {
    OFF("off", "关", 0, "none"),
    AUTO("auto", "自动", -1, null),
    LOW("low", "低", 1000, "low"),
    MEDIUM("medium", "中", 2000, "medium"),
    HIGH("high", "高", 8000, "high"),
    // ★ 极高/最高在 OpenAI 线只有 high 可用 ⇒ 按 high 发（✗ 不塞 gpt 不认的值）
    XHIGH("xhigh", "极高", 16000, "high"),
    MAX("max", "最高", 32000, "high");

    companion object {
        val ALL: List<ReasoningLevel> get() = entries
        // ★ lazy：不在 companion 初始化期读 entries（避免初始化顺序坑）
        private val byId: Map<String, ReasoningLevel> by lazy { entries.associateBy { it.id } }

        /** 认不出的 id ⇒ 回落 [OFF]（✗ 不崩） */
        fun of(id: String?): ReasoningLevel = byId[(id ?: "").trim().lowercase()] ?: OFF

        /** 状态行 / 面板用：`关` / `中` / `极高`… */
        fun labelOf(id: String?): String = of(id).label
    }
}

/** 推理参数走哪条线（按端点 host 认；认不出 = NONE ⇒ 一个都不发） */
enum class ReasoningWire(val label: String) {
    /** OpenAI 兼容：`reasoning_effort` */
    OPENAI_EFFORT("reasoning_effort"),

    /** Google/Gemini：`thinkingBudget` */
    GEMINI_BUDGET("thinkingBudget"),

    /** 认不出的家 ⇒ ✗ 不发任何推理参数（如实） */
    NONE("不支持");

    companion object {
        /**
         * ★ 唯一判口（引擎与 UI 的提示文案都走它，✗ 别各写一份）。
         *   · 空 baseUrl ⇒ NONE（无从判断 ⇒ 不发）
         *   · Google/Gemini 域 ⇒ GEMINI_BUDGET
         *   · 其余 OpenAI 兼容域 ⇒ OPENAI_EFFORT
         */
        fun of(baseUrl: String): ReasoningWire {
            val u = (baseUrl ?: "").lowercase()
            if (u.isBlank()) return NONE
            return when {
                u.contains("googleapis") || u.contains("generativelanguage") -> GEMINI_BUDGET
                else -> OPENAI_EFFORT
            }
        }
    }
}
