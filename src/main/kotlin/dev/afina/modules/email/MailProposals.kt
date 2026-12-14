package dev.afina.modules.email

import dev.afina.core.integrations.ModuleStorage

/**
 * One use, bound to the preview that the owner actually saw. Proposals survive
 * an app restart for the same lifetime as the core confirmation.
 */
internal class MailProposals(
    private val storageFor: (String) -> ModuleStorage? = { null },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Proposal(val tool: String, val ids: List<String>, val expires: Long)

    private val lock = Any()
    private val fallback = mutableMapOf<String, MutableMap<String, Proposal>>()

    fun prepare(user: String, key: String, tool: String, ids: List<String>): Boolean = synchronized(lock) {
        val now = clock()
        val pending = load(user)
        prune(pending, now)
        if (pending.containsKey(key)) {
            save(user, pending)
            return false
        }
        pending[key] = Proposal(tool, ids.toList(), now + TTL)
        save(user, pending)
        true
    }

    fun consume(user: String, key: String, tool: String, ids: List<String>): List<String>? = synchronized(lock) {
        val now = clock()
        val pending = load(user)
        prune(pending, now)
        val proposal = pending[key]
        if (proposal == null || proposal.tool != tool || (tool == "email.delete" && proposal.ids != ids)) {
            save(user, pending)
            return null
        }
        pending.remove(key)
        save(user, pending)
        proposal.ids
    }

    private fun load(user: String): MutableMap<String, Proposal> {
        val storage = storageFor(user) ?: return fallback.getOrPut(user) { mutableMapOf() }
        val raw = storage.getString(KEY) ?: return mutableMapOf()
        val out = mutableMapOf<String, Proposal>()
        for (line in raw.split('\n')) {
            val parts = line.split('\t')
            if (parts.size < 4) continue
            val expires = parts[2].toLongOrNull() ?: continue
            val ids = if (parts[3].isBlank()) emptyList() else parts[3].split(',')
            out[parts[0]] = Proposal(parts[1], ids, expires)
        }
        return out
    }

    private fun save(user: String, pending: Map<String, Proposal>) {
        val storage = storageFor(user)
        if (storage == null) {
            fallback[user] = pending.toMutableMap()
            return
        }
        storage.putString(
            KEY,
            pending.entries.joinToString("\n") { (key, p) ->
                "$key\t${p.tool}\t${p.expires}\t${p.ids.joinToString(",")}"
            },
        )
    }

    private fun prune(pending: MutableMap<String, Proposal>, now: Long) {
        pending.entries.removeIf { it.value.expires <= now }
    }

    private companion object {
        const val KEY = "mail.proposals"
        const val TTL = 600_000L
    }
}
