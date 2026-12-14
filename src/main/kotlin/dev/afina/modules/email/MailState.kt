package dev.afina.modules.email

import dev.afina.core.integrations.ModuleHost

private const val SEEN_LIMIT = 500

/**
 * What the owner has already been shown, per Gmail account. Gmail's own unread
 * flag is left alone: mail stays unread in Gmail, while Afina stops repeating
 * the same digest.
 */
internal interface MailSeenStore {
    fun lastSeen(user: String, account: String): Long
    fun seen(user: String, account: String): Set<String>
    fun mark(user: String, account: String, at: Long, ids: Collection<String>)
}

internal class MemoryMailSeenStore : MailSeenStore {
    private val last = mutableMapOf<String, Long>()
    private val ids = mutableMapOf<String, LinkedHashSet<String>>()

    private fun key(user: String, account: String) = "$user|$account"

    @Synchronized
    override fun lastSeen(user: String, account: String): Long = last[key(user, account)] ?: 0L

    @Synchronized
    override fun seen(user: String, account: String): Set<String> =
        ids[key(user, account)]?.toSet() ?: emptySet()

    @Synchronized
    override fun mark(user: String, account: String, at: Long, ids: Collection<String>) {
        val k = key(user, account)
        val merged = this.ids.getOrPut(k) { LinkedHashSet() }
        merged.addAll(ids)
        while (merged.size > SEEN_LIMIT) merged.remove(merged.first())
        if (at > (last[k] ?: 0L)) last[k] = at
    }
}

internal class ModuleMailSeenStore(
    private val host: ModuleHost,
    private val moduleId: String,
) : MailSeenStore {
    private val lock = Any()

    override fun lastSeen(user: String, account: String): Long =
        storage(user).getString(lastKey(account))?.toLongOrNull() ?: 0L

    override fun seen(user: String, account: String): Set<String> =
        storage(user).getString(idsKey(account))
            ?.split(',')
            ?.filter { it.isNotBlank() }
            ?.toSet()
            ?: emptySet()

    override fun mark(user: String, account: String, at: Long, ids: Collection<String>) {
        synchronized(lock) {
            val storage = storage(user)
            val merged = LinkedHashSet(seen(user, account))
            merged.addAll(ids)
            while (merged.size > SEEN_LIMIT) merged.remove(merged.first())
            storage.putString(idsKey(account), merged.joinToString(","))
            val previous = storage.getString(lastKey(account))?.toLongOrNull() ?: 0L
            if (at > previous) storage.putString(lastKey(account), at.toString())
        }
    }

    private fun storage(user: String) = host.storage(moduleId, user)
    private fun lastKey(account: String) = "mail.$account.lastSeenAt"
    private fun idsKey(account: String) = "mail.$account.seenIds"
}
