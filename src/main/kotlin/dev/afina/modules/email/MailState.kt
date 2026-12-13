package dev.afina.modules.email

import dev.afina.core.integrations.ModuleHost

private const val SEEN_LIMIT = 500

/**
 * What the owner has already been shown. Gmail's own unread flag is left alone:
 * mail stays unread in Gmail, while Afina stops repeating the same digest.
 */
internal interface MailSeenStore {
    fun lastSeen(user: String): Long
    fun seen(user: String): Set<String>
    fun mark(user: String, at: Long, ids: Collection<String>)
}

internal class MemoryMailSeenStore : MailSeenStore {
    private val last = mutableMapOf<String, Long>()
    private val ids = mutableMapOf<String, LinkedHashSet<String>>()

    @Synchronized
    override fun lastSeen(user: String): Long = last[user] ?: 0L

    @Synchronized
    override fun seen(user: String): Set<String> = ids[user]?.toSet() ?: emptySet()

    @Synchronized
    override fun mark(user: String, at: Long, ids: Collection<String>) {
        val merged = this.ids.getOrPut(user) { LinkedHashSet() }
        merged.addAll(ids)
        while (merged.size > SEEN_LIMIT) merged.remove(merged.first())
        if (at > (last[user] ?: 0L)) last[user] = at
    }
}

internal class ModuleMailSeenStore(
    private val host: ModuleHost,
    private val moduleId: String,
) : MailSeenStore {
    private val lock = Any()

    override fun lastSeen(user: String): Long =
        storage(user).getString(KEY_LAST)?.toLongOrNull() ?: 0L

    override fun seen(user: String): Set<String> =
        storage(user).getString(KEY_IDS)
            ?.split(',')
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?: emptySet()

    override fun mark(user: String, at: Long, ids: Collection<String>) {
        synchronized(lock) {
            val storage = storage(user)
            val merged = LinkedHashSet(seen(user))
            merged.addAll(ids)
            while (merged.size > SEEN_LIMIT) merged.remove(merged.first())
            storage.putString(KEY_IDS, merged.joinToString(","))
            val previous = storage.getString(KEY_LAST)?.toLongOrNull() ?: 0L
            if (at > previous) storage.putString(KEY_LAST, at.toString())
        }
    }

    private fun storage(user: String) = host.storage(moduleId, user)

    private companion object {
        const val KEY_LAST = "mail.lastSeenAt"
        const val KEY_IDS = "mail.seenIds"
    }
}
