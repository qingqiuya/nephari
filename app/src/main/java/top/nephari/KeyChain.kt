package top.nephari

/**
 * ★★ 2026-12-05：**key 优先级链** —— 一处定义、纯函数（✗ 不读 SharedPreferences、不碰保险柜）。
 *
 * 为什么单拎出来：
 *   key 有三个来源 —— **岗位覆盖**（`Prefs.keyOverride(role)`）· **主配置**（`Prefs.apiKey`）·
 *   **池里同 baseUrl 那条连接的 key**（`ModelStore.keyForBase`）。以前每个调用点自己写一遍
 *   `a.ifBlank { b }`，少写最后一跳就是「界面说 Key 已设、发出去却没带」⇒
 *   DeepSeek 回 `401 Authentication Fails (governor)`（实测：完全不带头才是这句）。
 *
 * 现在只有 `Prefs.effectiveKey()` 调它；调用点**只准拿结果、不再自己拼**。
 * 纯函数 ⇒ 单测直接覆盖优先级（`KeyChainTest`），不必起 Android 环境。
 */
object KeyChain {

    /**
     * @param roleKey 岗位自己的 key（没有就传空串）
     * @param mainKey 主配置 key
     * @param poolKey 连接池里同 baseUrl 那条连接的 key（没有就传空串）
     */
    fun pick(roleKey: String, mainKey: String, poolKey: String): String =
        roleKey.trim().ifBlank { mainKey.trim() }.ifBlank { poolKey.trim() }
}
