package top.nephari.data

import android.content.Context
import android.content.SharedPreferences

/**
 * 模型能力表（依据 `10-模型岗位设计.md`）
 *
 * ★ 三条铁律：
 *   ① **键 = provider + base_url + model_id 组合** —— 同名模型不同渠道能力不一样
 *      （2026-09-23 实测坐实：同一个 DeepSeek provider 下，
 *        `deepseek-v4-flash/chat/reasoner` 能吃图，`deepseek-v4-pro` 不吃 —— base_url 与 key 完全相同）
 *   ② **每格记录来源**：声明 / 探测 / 运行时自修正 —— 三种可信度不同
 *   ③ ★ **人工改过的，自动不许覆盖**（source=MANUAL 之后，探测/运行时都只能读不能写）
 *
 * 存储：SharedPreferences（不引 DataStore；条目少）
 *   key   = "cap|<provider>|<baseUrl>|<modelId>|<capKey>"
 *   value = "<0|1>|<SOURCE>|<ts>"
 */
enum class Capability(val key: String, val label: String) {
    IMAGE_IN("image_in", "看图（吃图片输入）"),
    AUDIO_IN("audio_in", "听音频"),
    AUDIO_OUT("audio_out", "出音频"),
    /**
     * ★★ 2026-12-04：**出图片**（生图岗位的准入能力）。
     *   ★ 与 [AUDIO_OUT] 同一个思路：不是“这个模型能聊”，而是“它这一路本事有没有”。
     *   ★ 没有结论（null）⇒ 候选里**照样保留**（让用户自己判断），明确 false 才过滤掉
     *     —— 与 `ModelStore.candidatesFor` 现有口径一致。
     */
    IMAGE_OUT("image_out", "出图片"),
    /**
     * ★★ 2026-12-05：**出视频**（视频岗位的准入能力）。
     *   ★ 与 [IMAGE_OUT] 同一口径：没有结论（null）⇒ 候选里保留；明确 false 才过滤。
     *   ★ 视频是**异步任务**（提交 → 轮询），跟生图不是一条路 —— 见 `data/VideoGenClient.kt`
     */
    VIDEO_OUT("video_out", "出视频"),
    TOOLS("tools", "工具调用"),
    STREAM("stream", "流式输出"),
    JSON_MODE("json_mode", "结构化输出"),
}

enum class CapSource {
    /** 种子表/用户手填的声明 —— 可信度最低（实测已证伪过：声明 text-only 的其实能吃图） */
    DECLARED,
    /** 主动探测（极小已知图，读对才算过）—— 可信度高 */
    PROBED,
    /** 运行时自修正（真撞到不支持/自称看不到）—— 事后证据 */
    RUNTIME,
    /** ★ 人工指定 —— 最高优先级，自动永远不覆盖 */
    MANUAL,
}

data class CapValue(val value: Boolean, val source: CapSource, val ts: Long, val seeded: Boolean = false) {
    /** 只有 MANUAL 是"锁住"的 */
    val locked: Boolean get() = source == CapSource.MANUAL

    /** ★ UI 用：来源的人话 —— **"声明"和"内置声明"是两回事**（别让用户看成他自己填的） */
    val sourceLabel: String
        get() = when {
            source == CapSource.MANUAL -> "人工 ★锁定"
            source == CapSource.PROBED -> "探测（实测）"
            source == CapSource.RUNTIME -> "运行时修正"
            seeded -> "内置声明（种子表）"
            else -> "声明/手填"
        }
}

object CapabilityStore {

    /**
     * ★ G2：内置**声明种子表**（评审 54 §三）
     *
     * 为什么需要：没有它时能力位**开局全空** ⇒ 用户只看到“自动（未测）”，
     *   而“值不值得花钱测一下”这个决定他没法做（不知道基线）。
     *
     * ★ 可信度**最低**的一档（`DECLARED`）—— 只当默认值，**探测和人工都盖得过它**。
     * ★ 只放**实测过的**（2026-09-23 深夜 · 同一 DeepSeek key · 见 `10-模型岗位设计.md`）：
     *   `deepseek-v4-flash` / `-chat` / `-reasoner` 读对 `K7Q`（245/219/245 tokens）⇒ 支持看图
     *   `deepseek-v4-pro` 答“图片未能加载”（114 tokens）⇒ 不支持
     *   `TOOLS`/`STREAM` = 支持：本 App 就是用它们跑工具调用 + 流式的（有实证）
     * ★ 按 **model_id 片段**匹配（provider/base_url 各不相同，但同名模型能力一样）
     */
    private val SEED: List<Pair<String, Map<Capability, Boolean>>> = listOf(
        "deepseek-v4-flash" to mapOf(
            Capability.IMAGE_IN to true, Capability.TOOLS to true, Capability.STREAM to true,
        ),
        "deepseek-v4-chat" to mapOf(
            Capability.IMAGE_IN to true, Capability.TOOLS to true, Capability.STREAM to true,
        ),
        "deepseek-v4-reasoner" to mapOf(
            Capability.IMAGE_IN to true, Capability.TOOLS to true, Capability.STREAM to true,
        ),
        "deepseek-v4-pro" to mapOf(
            Capability.IMAGE_IN to false, Capability.TOOLS to true, Capability.STREAM to true,
        ),
    )

    private fun seedOf(model: String, cap: Capability): Boolean? {
        val m = model.lowercase()
        return SEED.firstOrNull { m.contains(it.first) }?.second?.get(cap)
    }

    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.applicationContext.getSharedPreferences("caps", Context.MODE_PRIVATE)
    }

    fun get(provider: String, baseUrl: String, model: String, cap: Capability): CapValue? {
        if (!::sp.isInitialized) return null
        val raw = sp.getString(k(provider, baseUrl, model, cap), null)
        if (raw == null) {
            // ★ 没存过 ⇒ 查种子表（可信度最低；探测/人工随便盖）
            val s = seedOf(model, cap) ?: return null
            return CapValue(s, CapSource.DECLARED, 0L, seeded = true)
        }
        val p = raw.split('|')
        if (p.size < 3) return null
        val src = runCatching { CapSource.valueOf(p[1]) }.getOrDefault(CapSource.DECLARED)
        return CapValue(p[0] == "1", src, p[2].toLongOrNull() ?: 0L)
    }

    /**
     * 写入。
     * ⚠️ 三条守则：
     *   · 已存在 MANUAL 时，非 MANUAL 的写入**直接拒绝**（返回 false）
     *   · RUNTIME 不覆盖 PROBED（探测比事后归因可信）
     *   · 同源同值不重复写（避免时间戳乱跳）
     */
    fun put(
        provider: String, baseUrl: String, model: String, cap: Capability,
        value: Boolean, source: CapSource,
    ): Boolean {
        if (!::sp.isInitialized) return false
        val cur = get(provider, baseUrl, model, cap)
        if (cur != null) {
            if (cur.locked && source != CapSource.MANUAL) return false          // 人工锁
            if (cur.source == CapSource.PROBED && source == CapSource.RUNTIME) return false
            if (cur.value == value && cur.source == source) return true
        }
        sp.edit()
            .putString(k(provider, baseUrl, model, cap), (if (value) "1" else "0") + "|" + source.name + "|" + System.currentTimeMillis())
            .apply()
        return true
    }

    /** 人工指定（会把该格锁住） */
    fun setManual(provider: String, baseUrl: String, model: String, cap: Capability, value: Boolean): Boolean =
        put(provider, baseUrl, model, cap, value, CapSource.MANUAL)

    /** 清除该格（用户点"重新探测"前用；清掉 MANUAL 锁也就解了） */
    fun clear(provider: String, baseUrl: String, model: String, cap: Capability) {
        if (!::sp.isInitialized) return
        sp.edit().remove(k(provider, baseUrl, model, cap)).apply()
    }

    /** 换渠道/换模型时**不该误用**旧结论 —— 键里已经含 base_url，所以天然隔离；
     *  这个方法用于"清掉某个 provider 下的全部结论" */
    fun clearModel(provider: String, baseUrl: String, model: String) {
        if (!::sp.isInitialized) return
        val prefix = "cap|" + norm(provider, baseUrl, model) + "|"
        sp.edit().apply {
            sp.all.keys.filter { it.startsWith(prefix) }.forEach { remove(it) }
        }.apply()
    }

    /** 调试/UI 用：把某模型的全部格子列出来 */
    fun all(provider: String, baseUrl: String, model: String): Map<Capability, CapValue> =
        Capability.entries.mapNotNull { c -> get(provider, baseUrl, model, c)?.let { c to it } }.toMap()

    /**
     * ★ **唯一的 provider key 推导处**（一处定义，全项目共用）
     *   教训（2026-09-24 实测）：探测那边硬编码 "deepseek"、手动那边用 host → **同一绑定两个键**，
     *   结果"人工锁压过自动"形同虚设。键必须只有一处来源。
     */
    fun providerKey(baseUrl: String): String =
        runCatching { java.net.URI(baseUrl.trim()).host ?: "custom" }.getOrDefault("custom")

    private fun k(provider: String, baseUrl: String, model: String, cap: Capability) =
        "cap|" + norm(provider, baseUrl, model) + "|" + cap.key

    private fun norm(provider: String, baseUrl: String, model: String) =
        provider.trim().lowercase() + "|" + baseUrl.trim().trimEnd('/').lowercase() + "|" + model.trim()
}
