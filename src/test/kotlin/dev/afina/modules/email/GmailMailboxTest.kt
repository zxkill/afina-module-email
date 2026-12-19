package dev.afina.modules.email

import dev.afina.core.integrations.*
import dev.afina.core.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.URLDecoder

class GmailMailboxTest {
    private val writes = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val modifyBodies = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val queries = java.util.Collections.synchronizedList(mutableListOf<String>())
    private val messageGets = java.util.Collections.synchronizedList(mutableListOf<String>())
    private var inbox = listOf("aa", "bb")
    private var unread = linkedSetOf("aa", "bb")
    private val important = mutableSetOf("aa")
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
                    if (path.endsWith("/modify") || path == "messages/batchModify") modifyBodies += body
                    if (path != "messages/batchModify") put("id", id)
                }
                path.startsWith("labels/") -> {
                    val label = path.substringAfter("labels/").substringBefore('?')
                    val unreadTotal = if (label == "UNREAD") unread.size else 0
                    put("messagesTotal", unreadTotal); put("messagesUnread", unreadTotal)
                }
                path.startsWith("messages?") -> {
                    val query = URLDecoder.decode(path.substringAfter("q=", "").substringBefore("&"), "UTF-8")
                    queries += query
                    val max = Regex("maxResults=(\\d+)").find(path)?.groupValues?.get(1)?.toIntOrNull() ?: 100
                    var matching = if ("is:unread" in query) inbox.filter { it in unread } else inbox
                    if ("is:important" in query) matching = matching.filter { it in important }
                    if ("from:alfabank" in query) matching = matching.filter { it in setOf("aa") }
                    put("messages", buildJsonArray { matching.take(max).forEach { add(buildJsonObject { put("id", it) }) } })
                    if (matching.size >= max) put("nextPageToken", "more")
                }
                else -> {
                    check(id != "unavailable")
                    messageGets += id
                    put("id", id)
                    put("internalDate", (internalAt[id] ?: 0L).toString())
                    put("labelIds", buildJsonArray {
                        if (id in unread) add("UNREAD")
                        if (id in important) add("IMPORTANT")
                    })
                    put("payload", buildJsonObject {
                        put("headers", buildJsonArray {
                            val subject = if (id in receiptIds) "Ваш чек за покупку" else "Subject " + id.uppercase()
                            if (id == "aa") add(buildJsonObject { put("name", "From"); put("value", "Сервис <no-reply@example.test>") })
                            add(buildJsonObject { put("name", "Subject"); put("value", subject) })
                        })
                        if (path.contains("format=full")) {
                            put("mimeType", "text/plain")
                            put("body", buildJsonObject {
                                put("data", java.util.Base64.getUrlEncoder().withoutPadding()
                                    .encodeToString("Тело письма".toByteArray(Charsets.UTF_8)))
                            })
                        }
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
        category: String = "ads",
        query: String? = null,
        from: String? = null,
        refreshToken: String? = null,
        idArg: String? = null,
    ): ToolCallResult {
        val principal = AuthenticatedPrincipal("phone", user, Role.USER, AuthLevel.USER, "user", Long.MAX_VALUE)
        val request = CoreRequest(key, key, "session", "phone", principal, null, AuthLevel.USER, user,
            InputType.AUDIO, "test", timestamp = 0, locale = "ru", timezone = "UTC", origin = "wake",
            capabilities = emptySet(), executionDeadline = Long.MAX_VALUE, local = true)
        val args = buildJsonObject {
            put("category", category)
            if (proposalId != null) put("proposalId", proposalId)
            if (since != null) put("since", since)
            if (query != null) put("query", query)
            if (from != null) put("from", from)
            if (idArg != null) put("id", idArg)
            if (ids.isNotEmpty()) put("ids", JsonArray(ids.map { JsonPrimitive(it) }))
        }
        val secrets = refreshToken?.let { token -> buildJsonObject { put("refreshToken", token) } }
        return mailbox.execute("fake", user, ToolCallContext(key, principal, user, "phone", request.takeUnless { direct },
            "session", args, confirmed = confirmed, secrets = secrets), tool)
    }

    @Test fun listAndSpecificDeletion() {
        val list = call("email.list", "list")
        assertTrue(list.displayText, list.displayText!!.contains("1. Сервис <no-reply@example.test> — Subject AA"))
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
        val deleted = call("email.delete", "one", true, ids)
        assertTrue(deleted.ok)
        assertTrue(deleted.text, "Готово" in deleted.text && "1 письмо" in deleted.text && "Subject" !in deleted.text)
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
        assertEquals(setOf("messages/aa/trash", "messages/bb/trash"), writes.toSet())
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
        assertEquals(setOf("messages/aa/trash", "messages/bb/trash"), writes.toSet())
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
        assertFalse(first.text, "Subject" in first.text)

        now += 60_000
        val quiet = call("email.summary", "quiet")
        assertTrue(quiet.text, quiet.text.contains("Новых писем") && quiet.text.contains("нет"))

        now += 60_000
        inbox = inbox + "cc"
        unread += "cc"
        internalAt["cc"] = now
        val fresh = call("email.summary", "fresh")
        assertTrue(fresh.text, fresh.text.contains("1 новое письмо"))
        assertFalse(fresh.text, "Subject" in fresh.text)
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
        val result = call("email.mark_read", "read", ids = listOf("aa", "bb"))
        assertTrue(result.ok)
        assertEquals(listOf("messages/batchModify"), writes)
        assertEquals(1, modifyBodies.size)
        val body = modifyBodies.single()
        assertTrue(body, "aa" in body && "bb" in body && "UNREAD" in body)
    }

    @Test fun proposalsSurviveRestart() {
        val storage = FakeStorage()
        val first = MailProposals(storageFor = { storage }, clock = { 1_000L })
        assertTrue(first.prepare("u", "dialog:1", "email.delete", listOf("aa")))
        val second = MailProposals(storageFor = { storage }, clock = { 1_001L })
        assertEquals(listOf("aa"), second.consume("u", "dialog:1", "email.delete", listOf("aa")))
        assertNull(second.consume("u", "dialog:1", "email.delete", listOf("aa")))
    }

    @Test fun cleanupUsesQueryAndFromFilter() {
        val pending = call("email.cleanup", "target", category = "all", query = "from:alfabank", from = "Alfa Bank")
        assertTrue(pending.needsConfirmation)
        assertEquals(1, queries.size)
        val q = queries.single()
        assertTrue(q, "from:alfabank" in q)
        assertTrue(q, "from:\"Alfa Bank\"" in q)
    }

    @Test fun listCachesMetadataForDeletionPreview() {
        val list = call("email.list", "list")
        assertTrue(list.ok)
        val getsAfterList = messageGets.size
        assertEquals(2, getsAfterList)
        val pending = call("email.delete", "delete-one", ids = listOf("aa"))
        assertTrue(pending.needsConfirmation)
        assertEquals(getsAfterList, messageGets.size)
    }

    @Test fun readKeepsSpeechShortAndBodyOnScreen() {
        val result = call("email.read", "read", idArg = "aa")
        assertTrue(result.ok)
        assertTrue(result.text, "Тело письма" !in result.text && "Письмо от" in result.text)
        assertTrue(result.displayText.orEmpty(), "Тело письма" in result.displayText.orEmpty())
        val model = result.modelText.orEmpty()
        assertTrue(model, "[id=aa]" in model && "Тело письма" in model)
    }

    @Test fun seenStateIsSeparatedByAccount() {
        call("email.summary", "s1", refreshToken = "token-A")
        now += 60_000
        inbox = inbox + "cc"
        unread += "cc"
        internalAt["cc"] = now
        val other = call("email.summary", "s2", refreshToken = "token-B")
        assertTrue(other.displayText.orEmpty(), "Запомнил" in other.displayText.orEmpty())
        assertTrue(other.text, "новое письмо" !in other.text)
        val normal = call("email.summary", "s3", refreshToken = "token-A")
        assertTrue(normal.text, normal.text.contains("1 новое письмо"))
    }

    @Test fun proposalExpires() {
        var now = 0L
        val proposals = MailProposals { now }
        assertTrue(proposals.prepare("u", "A", "email.cleanup", listOf("aa")))
        now += 600_000
        assertNull(proposals.consume("u", "A", "email.cleanup", emptyList()))
    }

    @Test fun feedProjectionIsReadOnlyAndDoesNotConsumeTheCheckpoint() {
        internalAt["aa"] = now - 10_000
        internalAt["bb"] = now - 5_000
        val beforeLastSeen = seen.lastSeen("user", "default")
        val beforeSeen = seen.seen("user", "default")
        val items = mailbox.feed("fake", now - 60_000, null)!!
        assertEquals(listOf("aa"), items.map { it.ref })
        assertEquals("Сервис — Subject AA", items.single().text)
        assertTrue(items.single().important && items.single().personal)
        assertEquals("morning", items.single().topic)
        assertEquals(now - 10_000, items.single().at)
        assertEquals(beforeLastSeen, seen.lastSeen("user", "default"))
        assertEquals(beforeSeen, seen.seen("user", "default"))
        assertTrue(writes.isEmpty())
        assertTrue(queries.any { "is:unread" in it && "is:important" in it && "after:" in it })

        // Recheck by ref reflects external changes and never invents importance.
        assertEquals(listOf("aa"), mailbox.feed("fake", now - 60_000, "aa")!!.map { it.ref })
        assertTrue(mailbox.feed("fake", now - 60_000, "bb")!!.isEmpty())
        unread.remove("aa")
        assertTrue(mailbox.feed("fake", now - 60_000, "aa")!!.isEmpty())
        assertTrue(mailbox.feed("fake", now - 60_000, "bad/id")!!.isEmpty())
        assertTrue(writes.isEmpty())
    }

    @Test fun feedProjectionFailsClosedWhenGmailIsUnavailable() {
        internalAt["unavailable"] = now - 10_000
        assertNull(mailbox.feed("fake", now - 60_000, "unavailable"))
        assertTrue(writes.isEmpty())
    }

    @Test fun manifestUsesExactCommands() {
        val module = ModuleManifests.parse(File("manifest.json").readText())
        val validated = ModuleManifests.validate(module.copy(dexSha256 = "0".repeat(64)))
        assertTrue(validated.errors.toString(), validated.ok)
        assertTrue(module.triggers.all { it.match == "exact" })
        assertFalse(module.triggers.any { "покажи рекламу" in it.phrases })
    }
}

private class FakeStorage : ModuleStorage {
    private val values = mutableMapOf<String, String>()
    override fun getString(key: String): String? = values[key]
    override fun putString(key: String, value: String) { values[key] = value }
    override fun remove(key: String) { values.remove(key) }
    override fun file(name: String): File = File(name)
}
