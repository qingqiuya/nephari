package top.nephari.engine

import top.nephari.Prefs

/**
 * ★ 模型上下文窗口（2026-09-25 作者 —— 做法照 OpenClaw）
 *
 * 为什么要有它：压缩线 / 提醒线 / 进度条，**全都要"窗口"这个分母** ✗
 *
 * 来源分级（跟能力位一个套路 ✓）：
 *   ① **人工覆盖**（Prefs，最高优先，永不自动改 ✓）
 *   ② **内置种子表**（抄 OpenClaw 内置那几条 + 我们常用的几家 ✓）
 *   ③ **兜底默认** 128k（≈ 131,072 ✓）
 *
 * ⚠️ 还没做：读 provider 的 `/models` 拿 `context_length`（那要一次 HTTP 调用 ✓
 *    —— 不是不能做，是"每轮都问一次"太浪费 ✗；要做就做成"一次拉到就缓存"✓）
 * ⚠️ 老实说：OpenClaw 自己的内置表也只有 **5 条** ✗ ⇒ 大头靠 provider 元数据 + 手填 ✓
 *   我们照这个路子：表只打底，人工可盖 ✓
 */
object ContextWindow {

    /** 兜底（没有更好信息时） */
    const val DEFAULT = 131_072

    /** 内置种子表 —— key 用"模型名包含"匹配（大小写不敏感 ✓） */
    private val SEED: Map<String, Int> = mapOf(
        // ★ 抄自 OpenClaw 内置表（dist/defaults-*.mjs，2026-09-25 查证）
        "minimax-m2.7" to 196_608,
        "minimax-m3" to 524_288,
        "kimi-k3" to 1_048_576,
        "glm-5.1" to 202_752,
        // 常见几家（按名字包含匹配）
        "deepseek" to 131_072,
        "claude" to 200_000,
        "gpt-4o" to 128_000,
        "gpt-5" to 400_000,
        "gemini" to 1_048_576,
        "qwen" to 131_072,
        "glm-4" to 131_072,
    )

    /** 这个模型窗口多少（三档来源 ✓） */
    fun forModel(model: String): Int {
        Prefs.contextWindowOverride.takeIf { it > 0 }?.let { return it }          // ① 人工
        val m = model.lowercase()
        SEED.entries.firstOrNull { m.contains(it.key) }?.let { return it.value }  // ② 种子表
        return DEFAULT                                                            // ③ 兜底
    }

    /** 来源说明（给 UI / 日志 ✓ —— 来源可见才敢信 ✓） */
    fun sourceOf(model: String): String = when {
        Prefs.contextWindowOverride > 0 -> "人工设置"
        SEED.keys.any { model.lowercase().contains(it) } -> "内置表"
        else -> "兜底默认"
    }

    /** 人话："128k" / "1m" ✓
     *  ★ 2026-09-25 修④（回执 §五① 精度坑）：**<10k 显示原数** ——
     *    1500 曾被缩成 "1k"（1500/1024=1）✗ ⇒ 提醒行写成“到 1k 会触发自动压缩”，与实际 1500 对不上 ✗ */
    fun human(n: Int): String = when {
        n >= 1_048_576 -> "${n / 1_048_576}m"
        n >= 10_000 -> "${n / 1024}k"
        else -> "$n"
    }
}
