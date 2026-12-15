package top.nephari.engine

import top.nephari.Endpoint
import top.nephari.ModelRole
import top.nephari.Prefs
import top.nephari.data.Capability
import top.nephari.data.CapabilityStore

/**
 * ★ G3：**看图回落链** —— "带图这一轮到底发给谁"（依据 `10-模型岗位设计.md` §看图 · 三件套之③）
 *
 * 顺序（**乐观但诚实**）：
 *   ① 主模型**能吃图** ⇒ 就用主模型（少一跳、少一份钱）
 *   ② 主模型**明确不能**（或吃了也不知道）但用户配了看图槽位 ⇒ 走看图槽位
 *   ③ 都没有 ⇒ **null = 拦下** —— ★ 不原样照发（主模型不支持视觉时发出去必然失败）
 *
 * ★ 三种来源（内置声明 / 探测 / 人工）都算数；可信度低的后面会被探测/人工推翻。
 * ★ 看图槽位配成**主模型自己**时不当事（那等于没退路）—— 与设置页的校验同一条口径。
 */
object VisionRouter {

    /** ep = null ⇒ 拦下（别硬发） */
    data class Route(val ep: Endpoint?, val who: String, val why: String)

    fun resolve(convId: Long): Route {
        val mainModel = if (convId > 0) Prefs.modelForConv(convId) else Prefs.model
        if (mainModel.isBlank()) {
            return Route(null, "拦下", "主模型没配（先去设置页填模型和 key）")
        }
        val host = CapabilityStore.providerKey(Prefs.baseUrl)
        val cap = CapabilityStore.get(host, Prefs.baseUrl, mainModel, Capability.IMAGE_IN)
        // ★★ 2026-12-05：走唯一解析口 —— key 会回落连接池，apiPath / sendReasoning 也跟着连接走
        //   （以前这里是裸 `Endpoint(Prefs.baseUrl, Prefs.apiKey, mainModel)`：key 空、path 永远是默认值）
        val mainEp = Prefs.resolveEndpoint(ModelRole.CHAT, mainModel)
            ?: Endpoint(Prefs.baseUrl, Prefs.apiKey, mainModel)

        // 看图槽位：**只有真的另配了别的模型**才算一条退路
        val visionModel = Prefs.modelOverride(ModelRole.VISION)
        val hasVisionSlot = visionModel.isNotBlank() && visionModel.trim() != mainModel.trim()
        val visionEp = if (hasVisionSlot) Prefs.endpointFor(ModelRole.VISION) else null
        val capSrc = cap?.sourceLabel ?: "未测"

        return when {
            cap?.value == true ->
                Route(mainEp, "主模型", "主模型能吃图（来源：$capSrc）⇒ 不必跳")

            hasVisionSlot && visionEp != null ->
                Route(
                    visionEp, "看图模型",
                    "主模型" + (if (cap?.value == false) "不能吃图（来源：$capSrc）" else "吃图能力未知") +
                        " ⇒ 走看图槽位（${visionModel.trim()}）",
                )

            cap?.value == false ->
                Route(
                    null, "拦下",
                    "主模型不能吃图（来源：$capSrc），也没配看图模型 ⇒ 拦下（硬发必然失败）",
                )

            else ->
                Route(
                    mainEp, "主模型（乐观）",
                    "主模型吃图能力未知（来源：$capSrc）⇒ 先试它；撞到不支持会记「运行时自修正」",
                )
        }
    }
}
