package dev.afina.modules.email

/** One use, bound to the preview that the owner actually saw. */
internal class MailProposals(private val clock: () -> Long = System::currentTimeMillis) {
    private data class Proposal(val tool: String, val ids: List<String>, val expires: Long)
    private val pending = mutableMapOf<Pair<String, String>, Proposal>()

    @Synchronized
    fun prepare(user: String, key: String, tool: String, ids: List<String>): Boolean {
        pending.entries.removeIf { it.value.expires <= clock() }
        return pending.putIfAbsent(user to key, Proposal(tool, ids.toList(), clock() + 120_000)) == null
    }

    @Synchronized
    fun consume(user: String, key: String, tool: String, ids: List<String>): List<String>? {
        val proposal = pending[user to key] ?: return null
        if (proposal.tool != tool || proposal.expires <= clock()) return null
        if (tool == "email.delete" && proposal.ids != ids) return null
        pending.remove(user to key)
        return proposal.ids
    }
}
