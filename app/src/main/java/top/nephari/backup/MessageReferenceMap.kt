package top.nephari.backup

/** Only identities actually inserted from this package can be linked. Never infer from seq/text. */
internal class MessageReferenceMap {
    private data class Key(val convId: Long, val oldId: Long)
    private data class Target(val id: Long, val seq: Long, val role: String)
    private val targets = mutableMapOf<Key, Target>()
    private val ambiguous = mutableSetOf<Key>()

    fun record(convId: Long, oldId: Long, newId: Long, seq: Long, role: String) {
        if (oldId <= 0) return // Legacy packages did not export message identities.
        require(newId > 0)
        val key = Key(convId, oldId)
        if (targets.put(key, Target(newId, seq, role)) != null) ambiguous += key
    }

    fun message(convId: Long, oldId: Long): Long? {
        val key = Key(convId, oldId)
        return if (key in ambiguous) null else targets[key]?.id
    }

    fun favorite(convId: Long, oldId: Long, seq: Long, role: String): Long? {
        val key = Key(convId, oldId)
        val target = targets[key] ?: return null
        return if (key !in ambiguous && target.seq == seq && target.role == role) target.id else null
    }

    // SQLite AUTOINCREMENT message ids are positive. A distinct negative id keeps each
    // orphan snapshot removable without accidentally pointing at a present/future message.
    fun detachedId(index: Int): Long = -index.toLong() - 1L
}
