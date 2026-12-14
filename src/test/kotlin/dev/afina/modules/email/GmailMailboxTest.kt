package dev.afina.modules.email

import dev.afina.core.integrations.*
import dev.afina.core.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.URLDecoder

class GmailMailboxTest {
    private val writes = mutableListOf<String>()
    private val modifyBodies = mutableListOf<String>()
    private var inbox = listOf("aa", "bb")
    private var unread = linkedSetOf("aa", "bb")
    private val receiptIds = mutableSetOf<String>()
    private val internalAt = mutableMapOf("aa" to 1_000_000L, "bb" to 1_001_000L)
    private var now = 1_700_000_000_000L
    private val seen = MemoryMailSeenStore()

    private val mailbox = object : GmailMailbox(seen, { now }) {
        override fun gmailRequest(token: String, method: String, path: String, body: String): JsonObject = buildJsonObject {
            val id = path.substringAfter("messages/").substringBefore('?').substringBefore('/')
            when {
                method == "POST" -> {
                    writes += path
                    if (path.endsWith("/modify")) modifyBodies += body
                    put("id", id)
                }
                path.startsWith("labels/") -> { put("messagesTotal", 0); put("messagesUnread", 0) }
                path.startsWith("messages?") -> {
                    val query = URLDecoder.decode(path.substringAfter("q=", "").substringBefore("&"), "UTF-8")
                    val max = Regex("maxResults=(\\d+)").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 100
                    val matching = if ("is:unread" in query) inbox.filter { it in unread } else inbox
                    put("messages", buildJsonArray { matching.take(max).forEach { add(buildJsonObject { put("id", it) }) } })
                    if (matching.size >= max) put("nextPageToken", "more")
                }
                else -> {
                    check(id != "unavailable")
                    put("id", id)
                    put("internalDate", (internalAt[id] ?: 0L).toString())
                    put("labelIds", buildJsonArray { if (id in unread) add("UNREAD") })
                    put("payload", buildJsonObject {
                        put("headers", buildJsonArray {
                            val subject = if (id in receiptIds) "Ваш чек за покупку" else "Subject " + id.uppercase()
                            add(buildJsonObject { put("name", "Subject"); put("value", subject) })
                        })
                    })
                }
            }
        }
    }

    private fun call(
        tool: String,
        key: String,
        confirmed: Boolean = false,
        ids: List<String> = emptyList(),
        user: String = "user",
        direct: Boolean = false,
        proposalId: String? = null,
        since: String? = null,
    ): ToolCallResult {
        val principal = AuthenticatedPrincipal("phone", user, Role.USER, AuthLevel.USER, "user", Long.MAX_VALUE)
        val request = CoreRequest(key, key, "session", "phone", principal, null, AuthLevel.USER, user,
            InputType.AUDIO, "test", timestamp = 0, locale = "ru", timezone = "UTC", origin = "wake",
            capabilities = emptySet(), executionDeadline = Long.MAX_VALUE, local = true)
        val args = buildJsonObject {
            put("category", "ads")
            if (proposalId != null) put("proposalId", proposalId)
            if (since != null) put("since", since)
            if (ids.isNotEmpty()) put("ids", JsonArray(ids.map { JsonPrimitive(it) }))
        }
        return mailbox.execute("fake", user, ToolCallContext(key, principal, user, "phone", request.takeUnless { direct },
            "session", args, confirmed = confirmed), tool)
    }

    @Test fun listAndSpecificDeletion() {
        val list = call("email.list", "list")
        assertTrue(list.displayText!!.contains("1. неизвестный — Subject AA"))
        assertFalse(list.displayText!!.contains("id="))
        assertFalse(list.text.contains("Subject"))
        assertTrue(list.modelText!!.contains("1. [id=aa]"))
        val ids = listOf("aa")
        assertFalse(call("email.delete", "one", true, ids).ok)
        val pending = call("email.delete", "one", ids = ids)
        assertTrue(pending.needsConfirmation)
        assertTrue("Subject AA" in pending.confirmationPrompt!!)
        assertFalse("id=aa" in pending.confirmationPrompt!!)
        assertTrue("1. [id=aa]" in pending.modelText!!)
        assertFalse(call("email.delete", "one", true, listOf("bb")).ok)
        assertFalse(call("email.delete", "one", true, ids, "other").ok)
        assertTrue(writes.isEmpty())
        assertTrue(call("email.delete", "one", true, ids).ok)
        assertFalse(call("email.delete", "one", true, ids).ok)
        assertEquals(listOf("messages/aa/trash"), writes)
    }

    @Test fun concurrentPreviewsNeverTradeTargets() {
        assertTrue(call("email.cleanup", "A").needsConfirmation)
        inbox = listOf("cc")
        assertTrue(call("email.cleanup", "B").needsConfirmation)
        assertFalse(call("email.cleanup", "A").ok)
        assertTrue(writes.isEmpty())
        assertTrue(call("email.cleanup", "A", true).ok)
        assertEquals(listOf("messages/aa/trash", "messages/bb/trash"), writes)
        assertTrue(call("email.cleanup", "B", true).ok)
        assertEquals("messages/cc/trash", writes.last())
    }

    @Test fun incompletePreviewCannotBeConfirmed() {
        val ids = listOf("aa", "unavailable")
        assertFalse(call("email.delete", "one", ids = ids).needsConfirmation)
        assertFalse(call("email.delete", "one", true, ids).ok)
        assertTrue(writes.isEmpty())
    }

    @Test fun directAndDialogApprovalsAreSeparate() {
        assertTrue(call("email.cleanup", "dialog").needsConfirmation)
        assertFalse(call("email.cleanup", "direct", true, direct = true, proposalId = "dialog").ok)
        val direct = call("email.cleanup", "first", direct = true)
        val id = direct.data!!.jsonObject.getValue("proposalId").jsonPrimitive.content
        assertFalse(call("email.cleanup", id, true).ok)
        assertTrue(writes.isEmpty())
        assertTrue(call("email.cleanup", "second", true, direct = true, proposalId = id).ok)
        assertEquals(listOf("messages/aa/trash", "messages/bb/trash"), writes)
    }

    @Test fun cleanupSkipsReceiptsFiledUnderPromotions() {
        receiptIds += "aa"
        val pending = call("email.cleanup", "receipts")
        assertTrue(pending.needsConfirmation)
        val prompt = pending.confirmationPrompt.orEmpty()
        assertFalse("AA" in prompt)
        assertTrue("BB" in prompt)
    }

    @Test fun countMatchesPageSize() {
        inbox = List(100) { it.toString() }
        unread = LinkedHashSet(inbox)
        inbox.forEachIndexed { index, id -> internalAt[id] = now - 10_000 + index }
        assertTrue(call("email.summary", "summary").text.contains("100+"))
    }

    @Test fun summaryRemembersWhatWasShown() {
        val first = call("email.summary", "first")
        assertTrue(first.text, first.text.contains("Непрочитанных: 2"))

        now += 60_000
        val quiet = call("email.summary", "quiet")
        assertTrue(quiet.text, quiet.text.contains("Новых писем") && quiet.text.contains("нет"))

        now += 60_000
        inbox = inbox + "cc"
        unread += "cc"
        internalAt["cc"] = now
        val fresh = call("email.summary", "fresh")
        assertTrue(fresh.text, fresh.text.contains("1 новое письмо"))
        val freshDisplay = fresh.displayText.orEmpty()
        assertTrue(freshDisplay, "Subject CC" in freshDisplay)
        assertTrue(fresh.modelText.orEmpty(), "[id=cc]" in fresh.modelText.orEmpty())

        now += 60_000
        val again = call("email.summary", "again")
        assertTrue(again.text, again.text.contains("Новых писем") && again.text.contains("нет"))
    }

    @Test fun explicitSinceDoesNotMoveTheCheckpoint() {
        call("email.summary", "first")
        now += 60_000
        inbox = inbox + "cc"
        unread += "cc"
        internalAt["cc"] = now

        val window = call("email.summary", "window", since = "24h")
        assertTrue(window.text, window.text.contains("1 новое письмо"))

        val normal = call("email.summary", "normal")
        assertTrue(normal.text, normal.text.contains("1 новое письмо"))
    }

    @Test fun widgetPreviewDoesNotConsumeNewMail() {
        call("email.summary", "first")
        now += 60_000
        inbox = inbox + "cc"
        unread += "cc"
        internalAt["cc"] = now

        val widget = call("email.summary", "widget", direct = true)
        assertTrue(widget.text, widget.text.contains("1 новое письмо"))

        val real = call("email.summary", "real")
        assertTrue(real.text, real.text.contains("1 новое письмо"))
    }

    @Test fun explicitMarkReadTouchesOnlyRequestedIds() {
        val result = call("email.mark_read", "read", ids = listOf("aa"))
        assertTrue(result.ok)
        assertEquals(listOf("messages/aa/modify"), writes)
        assertEquals(1, modifyBodies.size)
        assertTrue(modifyBodies.single().contains("UNREAD"))
    }

    @Test fun proposalExpires() {
        var now = 0L
        val proposals = MailProposals { now }
        assertTrue(proposals.prepare("u", "A", "email.cleanup", listOf("aa")))
        now += 600_000
        assertNull(proposals.consume("u", "A", "email.cleanup", emptyList()))
    }

    @Test fun manifestUsesExactCommands() {
        val module = ModuleManifests.parse(File("manifest.json").readText())
        val validated = ModuleManifests.validate(module.copy(dexSha256 = "0".repeat(64)))
        assertTrue(validated.errors.toString(), validated.ok)
        assertTrue(module.triggers.all { it.match == "exact" })
        assertFalse(module.triggers.any { "покажи рекламу" in it.phrases })
    }
}
