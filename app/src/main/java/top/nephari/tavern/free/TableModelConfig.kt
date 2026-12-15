package top.nephari.tavern.free

import top.nephari.Prefs
import top.nephari.data.ModelStore
import top.nephari.engine.ChatApi
import top.nephari.engine.ChatApiFactory

/** 主模型客户端（与聊天同一个解析口；不写配置、不进日志）。 */
object TableModelConfig {
    fun available(base: String, model: String, key: String, login: Boolean): Boolean =
        base.isNotBlank() && model.isNotBlank() && (key.isNotBlank() || login)

    // Same main configuration and factory as ordinary chat; never writes configuration.
    // ★★ 2026-12-05：走 `Prefs.resolveEndpoint`（唯一解析口）—— 以前自己拼 key 漏了回落连接池
    fun client(): ChatApi? {
        val ep = Prefs.resolveEndpoint(top.nephari.ModelRole.CHAT) ?: return null
        if (!available(ep.baseUrl, ep.model, ep.apiKey, ModelStore.hasLoginCredential(ep.baseUrl))) return null
        val connection = ModelStore.connectionByBase(ep.baseUrl)
        if (connection?.enabled == false || connection?.models?.any {
                it.modelId == ep.model && !it.enabled
            } == true) return null
        return ChatApiFactory.of(ep)
    }
}
