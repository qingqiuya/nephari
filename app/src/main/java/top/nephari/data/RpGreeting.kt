package top.nephari.data

import top.nephari.engine.ChatMsg

/**
 * 角色卡开场白（2026-12-05）。
 *
 * 只在一个新会话**还没有任何消息**时放一条 assistant（`first_mes` / 第一个备选），
 * 之后它就只是一条普通历史，不会再重复。用户自己删光消息后再进来会重新放一次 ——
 * 这是有意的（那张卡的开场白本来就是它的第一句）。
 *
 * 不做「伪造用户消息」：开场白只有 assistant 一侧；用户可以直接接着说话。
 */
object RpGreeting {

    fun seed(convId: Long): Boolean {
        if (convId <= 0) return false
        if (ConversationRepo.hasMessages(convId)) return false
        val personaId = runCatching { ConversationRepo.personaOf(convId) }.getOrDefault(-1L)
        if (personaId <= 0) return false
        val persona = runCatching { PersonaStore.byId(personaId) }.getOrNull() ?: return false
        val card = RpCard.fromPersona(persona) ?: return false
        val opener = card.opener() ?: return false
        val user = runCatching {
            UserProfileStore.get().let { it.call.ifBlank { it.name } }
        }.getOrDefault("")
        val text = RpCard.render(opener, persona.name, user).trim()
        if (text.isBlank()) return false
        ConversationRepo.append(convId, ChatMsg("assistant", text))
        return true
    }
}
