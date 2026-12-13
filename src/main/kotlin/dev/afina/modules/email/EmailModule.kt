package dev.afina.modules.email

import dev.afina.core.integrations.*

import dev.afina.core.model.PermissionDecision
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * First-party Gmail module (Google first). Reading, summary, review and trash
 * only: sending mail is explicitly out of scope (ТЗ §16.4).
 *
 * Deletion is two-step by design: `email.review` builds a proposal and only
 * `email.delete_proposed` moves that exact list to Trash. The core asks for
 * confirmation before the second call, so the model cannot delete on its own.
 */
class EmailModule(
    private val oauth: OAuthService,
    override val manifest: ModuleManifest,
) : BuiltinModule {

    private data class Proposal(
        val id: String,
        val ids: List<String>,
        val label: String,
        val createdAt: Long,
    )

    private val proposals = ConcurrentHashMap<String, Proposal>()

    override suspend fun authorize(context: ToolCallContext, tool: ToolManifest): PermissionDecision? {
        val userId = context.userId ?: return PermissionDecision(false, false, "user_required")
        if (!oauth.isAuthorized(userId, manifest.id)) {
            return PermissionDecision(false, false, "unauthorized")
        }
        return PermissionDecision(true, false, "oauth")
    }

    override suspend fun execute(context: ToolCallContext, tool: ToolManifest): ToolCallResult {
        val userId = context.userId ?: return ToolCallResult.failure("permission_denied", "Войдите в аккаунт.")
        val token = oauth.token(userId, manifest)
        if (!token.ok) {
            return ToolCallResult.failure(token.errorCode ?: "unauthorized", token.message ?: "Нет доступа к Gmail.")
        }
        return try {
            when (tool.name) {
                "email.list" -> list(token.token!!, context.args)
                "email.summary" -> summary(token.token!!)
                "email.review" -> review(token.token!!, context.args, userId)
                "email.cleanup" -> cleanup(token.token!!, context.args, userId, context.confirmed)
                "email.read" -> read(token.token!!, context.args)
                "email.delete" -> delete(token.token!!, context.args, context.confirmed)
                "email.untrash" -> trash(token.token!!, context.args, undo = true)
                "email.delete_proposed" -> deleteProposed(token.token!!, context.args, userId)
                else -> ToolCallResult.failure("unknown_tool", "Неизвестный инструмент почты.")
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: GmailHttpError) {
            ToolCallResult.failure(
                if (e.status == 401) "unauthorized" else "gmail_http_error",
                gmailHint(e),
            )
        } catch (_: Exception) {
            ToolCallResult.failure("module_error", "Не удалось получить ответ Gmail. Проверьте соединение и обновите список.")
        }
    }

    override suspend fun health(): ToolCallResult = ToolCallResult(true, "Gmail API")

    // ------------------------------------------------------------------ reading

    private fun list(token: String, args: JsonObject): ToolCallResult {
        val limit = (args.intArg("limit") ?: 8).coerceIn(1, 20)
        val query = args.stringArg("query")?.trim().orEmpty()
        val messages = messageList(token, query, limit)
        val text = if (messages.isEmpty()) "Писем не найдено." else messages.joinToString("\n") { m ->
            "— ${m.from.ifBlank { "неизвестный" }}: ${m.subject.ifBlank { "(без темы)" } } (${m.date.take(16)})"
        }
        // The model needs ids to call email.delete; the user must not see them.
        val modelText = messages.joinToString("\n") { m ->
            "— ${m.from.ifBlank { "неизвестный" }}: ${m.subject.ifBlank { "(без темы)" } } (${m.date.take(16)}) [id=${m.id}]"
        }
        return ToolCallResult(true, text, buildJsonObject {
            put("count", messages.size)
            put("messages", buildJsonArray {
                messages.forEach { m ->
                    add(buildJsonObject {
                        put("id", m.id); put("from", m.from); put("subject", m.subject)
                        put("date", m.date); put("snippet", m.snippet); put("unread", m.unread)
                    })
                }
            })
        }, modelText = modelText)
    }

    /**
     * Short, honest summary: unread volume, important mail and category counts.
     * Category counts let the user say "удали рекламу" without guessing.
     */
    private data class LabelInfo(val unread: Int, val total: Int)

    private fun labelInfo(token: String, id: String): LabelInfo {
        val root = runCatching { gmailRequest(token, "GET", "labels/${enc(id)}") }.getOrNull()
            ?: return LabelInfo(0, 0)
        return LabelInfo(
            unread = root["messagesUnread"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
            total = root["messagesTotal"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
        )
    }

    private fun summary(token: String): ToolCallResult {
        // One search for unread plus cheap label counters. Gmail search is slow,
        // so the categories come from labels.get instead of six 100-id queries.
        val unreadCount = count(token, "is:unread")
        val spamLabel = labelInfo(token, "SPAM")
        if (unreadCount.value == 0) {
            val text = if (spamLabel.total > 0) {
                "Непрочитанных нет. В спаме: ${spamLabel.total}."
            } else {
                "Непрочитанных нет."
            }
            return ToolCallResult(true, text, buildJsonObject {
                put("unread", 0); put("spam", spamLabel.total)
            })
        }
        val important = labelInfo(token, "IMPORTANT").unread
        val ads = labelInfo(token, "CATEGORY_PROMOTIONS").total
        val social = labelInfo(token, "CATEGORY_SOCIAL").total
        val updates = labelInfo(token, "CATEGORY_UPDATES").total
        val top = if (important > 0) {
            messageList(token, "is:unread is:important", 3)
        } else {
            messageList(token, "is:unread -category:promotions -category:social", 3)
        }
        val categories = buildList {
            if (ads > 0) add("реклама $ads")
            if (social > 0) add("соцсети $social")
            if (updates > 0) add("уведомления $updates")
            if (spamLabel.total > 0) add("спам ${spamLabel.total}")
        }
        val text = buildString {
            append("Непрочитанных: ${countText(unreadCount)}")
            if (important > 0) append(", важных: $important")
            append(".")
            if (categories.isNotEmpty()) append(" В почте: ${categories.joinToString(", ")}.")
            if (top.isNotEmpty()) {
                append(if (important > 0) " Главное: " else " Последние: ")
                append(top.take(3).joinToString("; ") { "${it.from}: ${it.subject}" })
                append(".")
            }
            if (ads > 0 || spamLabel.total > 0) {
                append(" Скажите «покажи рекламу» или «покажи спам» — предложу список на удаление.")
            }
        }
        return ToolCallResult(true, text, buildJsonObject {
            put("unread", unreadCount.value); put("important", important)
            put("ads", ads); put("social", social)
            put("updates", updates); put("spam", spamLabel.total)
            put("latest", buildJsonArray {
                top.forEach { add(buildJsonObject { put("id", it.id); put("subject", it.subject) }) }
            })
        })
    }

    private fun countText(count: Count): String = if (count.capped) "500+" else count.value.toString()

    private fun read(token: String, args: JsonObject): ToolCallResult {
        val id = args.stringArg("id")?.trim().orEmpty()
        if (id.isBlank()) return ToolCallResult.failure("invalid_args", "Не указан id письма.")
        val message = fetchMessage(token, id, full = true)
        val text = buildString {
            append("От: ${message.from}\n")
            append("Тема: ${message.subject}\n")
            append("Дата: ${message.date}\n\n")
            append(message.body.take(4000))
        }
        return ToolCallResult(true, text, buildJsonObject {
            put("id", message.id); put("from", message.from); put("subject", message.subject)
        })
    }

    // ------------------------------------------------------ cleanup proposals

    /**
     * Read-only list of likely clutter. Gmail categories are the best signal:
     * ads live in Promotions, newsletters usually carry them too, spam is a
     * label. The result is kept as a proposal for `email.delete_proposed`.
     */
    private data class BuiltProposal(
        val entries: List<Pair<Mail, String>>,
        val ids: List<String>,
        val labels: String,
        val proposalId: String,
    )

    private fun buildProposal(token: String, args: JsonObject, userId: String): BuiltProposal {
        val category = (args.stringArg("category") ?: "ads").trim().lowercase()
        val limit = (args.intArg("limit") ?: 10).coerceIn(1, 20)
        val queries = when (category) {
            "spam" -> listOf("in:spam" to "спам")
            "social" -> listOf("category:social in:inbox" to "соцсети")
            "updates" -> listOf("category:updates in:inbox" to "уведомления")
            "forums" -> listOf("category:forums in:inbox" to "форумы")
            "old" -> listOf("older_than:90d in:inbox -is:starred" to "старые письма")
            "all" -> listOf(
                "category:promotions in:inbox" to "реклама",
                "category:social in:inbox" to "соцсети",
                "category:updates in:inbox" to "уведомления",
                "in:spam" to "спам",
            )
            else -> listOf("category:promotions in:inbox" to "реклама")
        }
        val found = LinkedHashMap<String, Pair<Mail, String>>()
        // For "all" take a slice from every category instead of filling the
        // whole limit from promotions alone.
        val perQuery = if (queries.size == 1) limit else (limit + queries.size - 1) / queries.size
        for ((query, label) in queries) {
            if (found.size >= limit) break
            val page = page(token, query, minOf(perQuery, limit - found.size))
            for (mail in page.messages) found.putIfAbsent(mail.id, mail to label)
        }
        if (found.isEmpty()) return BuiltProposal(emptyList(), emptyList(), "", "")
        val entries = found.values.take(limit)
        val ids = entries.map { it.first.id }
        val labels = entries.map { it.second }.distinct().joinToString(", ")
        pruneProposals()
        val proposalId = "mail_" + System.nanoTime().toString(36)
        proposals[userId] = Proposal(proposalId, ids, labels, System.currentTimeMillis())
        return BuiltProposal(entries, ids, labels, proposalId)
    }

    private fun proposalText(built: BuiltProposal, header: String): String = buildString {
        append(header)
        built.entries.forEachIndexed { index, (mail, _) ->
            append("\n")
            append(index + 1)
            append(". ")
            append(mail.from.ifBlank { "неизвестный" })
            append(" — ")
            append(mail.subject.ifBlank { "(без темы)" })
            append(" (")
            append(mail.date.take(16))
            append(")")
        }
    }

    /**
     * Read-only list of likely clutter. The voice gets a short phrase and the
     * chat gets the long list via displayText.
     */
    private fun review(token: String, args: JsonObject, userId: String): ToolCallResult {
        val built = buildProposal(token, args, userId)
        if (built.entries.isEmpty()) {
            return ToolCallResult(true, "Ничего для удаления не нашлось.", buildJsonObject { put("count", 0) })
        }
        val display = proposalText(
            built,
            "Кандидаты на удаление (${built.labels}): ${built.entries.size}.",
        ) + "\n\nНичего не удалено. Скажите «удаляй» — покажу подтверждение."
        val speech = "Нашёл ${built.entries.size} писем (${built.labels}). Список на экране."
        return ToolCallResult(true, speech, buildJsonObject {
            put("count", built.entries.size)
            put("category", args.stringArg("category") ?: "ads")
            put("proposalId", built.proposalId)
            put("ids", buildJsonArray { built.ids.forEach { add(JsonPrimitive(it)) } })
        }, displayText = display)
    }

    /**
     * Builds the same list and asks for confirmation right away: the core shows
     * [ToolCallResult.confirmationPrompt] in a scrollable dialog with
     * «Подтвердить»/«Отмена», and the voice reads only [text]. On approval the
     * tool runs with confirmed=true and trashes exactly that proposal.
     */
    private fun cleanup(token: String, args: JsonObject, userId: String, confirmed: Boolean): ToolCallResult {
        if (confirmed) return deleteProposed(token, args, userId)
        val built = buildProposal(token, args, userId)
        if (built.entries.isEmpty()) {
            return ToolCallResult(true, "Ничего для удаления не нашлось.", buildJsonObject { put("count", 0) })
        }
        val prompt = proposalText(
            built,
            "Удалить в Корзину ${built.entries.size} писем (${built.labels})?",
        ) + "\n\n«Подтвердить» — удалить, «Отмена» — оставить."
        return ToolCallResult(
            ok = false,
            text = "Нашёл ${built.entries.size} писем. Подтвердите удаление на экране.",
            data = buildJsonObject {
                put("count", built.entries.size)
                put("proposalId", built.proposalId)
                put("ids", buildJsonArray { built.ids.forEach { add(JsonPrimitive(it)) } })
            },
            displayText = prompt,
            needsConfirmation = true,
            confirmationPrompt = prompt,
        )
    }

    /** Trashes exactly the last reviewed list; never accepts model-invented ids. */
    private fun deleteProposed(token: String, args: JsonObject, userId: String): ToolCallResult {
        pruneProposals()
        val requested = args.stringArg("proposalId")?.trim()
        val proposal = proposals[userId]?.takeIf { requested.isNullOrBlank() || it.id == requested }
            ?: return ToolCallResult.failure(
                "invalid_args",
                "Сначала покажите список через email.review, затем подтвердите удаление.",
            )
        val done = mutableListOf<String>()
        for (id in proposal.ids) {
            val result = gmailRequest(token, "POST", "messages/${enc(id)}/trash")
            if (result.containsKey("id") || result.containsKey("labelIds")) done.add(id)
        }
        proposals.remove(userId)
        if (done.isEmpty()) return ToolCallResult.failure("partial_change", "Gmail не убрал письма. Обновите список.")
        val text = if (done.size == proposal.ids.size) {
            "Убрал в Корзину: ${done.size}. Вернуть можно словом «восстанови»."
        } else {
            "Убрал в Корзину: ${done.size} из ${proposal.ids.size}. Часть писем не изменилась."
        }
        return ToolCallResult(true, text, buildJsonObject {
            put("count", done.size)
            put("ids", buildJsonArray { done.forEach { add(JsonPrimitive(it)) } })
        })
    }

    /** Confirms the exact messages first, then trashes them. */
    private fun delete(token: String, args: JsonObject, confirmed: Boolean): ToolCallResult {
        val ids = args.arrayArg("ids")
        if (ids.isEmpty()) return ToolCallResult.failure("invalid_args", "Не указаны письма.")
        if (ids.size > 20) return ToolCallResult.failure("invalid_args", "Выберите до 20 писем.")
        if (!confirmed) {
            val previews = ids.mapNotNull { runCatching { fetchMessage(token, it, full = false) }.getOrNull() }
            val prompt = buildString {
                append("Удалить в Корзину ${ids.size} ${if (ids.size == 1) "письмо" else "писем"}?")
                previews.forEach { mail ->
                    append("\n")
                    append(mail.from.ifBlank { "неизвестный" })
                    append(" — ")
                    append(mail.subject.ifBlank { "(без темы)" })
                }
                append("\n\n«Подтвердить» — удалить, «Отмена» — оставить.")
            }
            return ToolCallResult(
                ok = false,
                text = "Удалить ${ids.size} ${if (ids.size == 1) "письмо" else "писем"}? Подтвердите на экране.",
                displayText = prompt,
                needsConfirmation = true,
                confirmationPrompt = prompt,
            )
        }
        return trash(token, args, undo = false)
    }

    private fun trash(token: String, args: JsonObject, undo: Boolean): ToolCallResult {
        val ids = args.arrayArg("ids")
        if (ids.isEmpty()) return ToolCallResult.failure("invalid_args", "Не указаны письма.")
        if (ids.size > 20) return ToolCallResult.failure("invalid_args", "Выберите до 20 писем.")
        val action = if (undo) "untrash" else "trash"
        var count = 0
        val done = mutableListOf<String>()
        for (id in ids) {
            val result = gmailRequest(token, "POST", "messages/${enc(id)}/$action")
            if (result.containsKey("id") || result.containsKey("labelIds")) {
                count++
                done.add(id)
            }
        }
        if (count != ids.size) return ToolCallResult.failure("partial_change", "Изменены не все письма. Обновите список.")
        val text = if (undo) "Возвращено писем: $count." else "Удалено в Корзину: $count. Undo доступен."
        return ToolCallResult(true, text, buildJsonObject {
            put("count", count); put("ids", buildJsonArray { done.forEach { add(JsonPrimitive(it)) } })
        })
    }

    private fun pruneProposals() {
        val cutoff = System.currentTimeMillis() - 10 * 60_000
        proposals.entries.removeIf { it.value.createdAt < cutoff }
    }

    // ------------------------------------------------------------ Gmail access

    private data class Mail(
        val id: String,
        val from: String,
        val subject: String,
        val date: String,
        val snippet: String,
        val body: String,
        val unread: Boolean,
        val newsletter: Boolean,
    )

    private data class Page(val messages: List<Mail>)
    private data class Count(val value: Int, val capped: Boolean)

    private fun count(token: String, query: String): Count {
        val root = gmailRequest(token, "GET", "messages?maxResults=100&q=${enc(query)}")
        val size = (root["messages"] as? JsonArray)?.size ?: 0
        return Count(size, size >= 100)
    }

    private fun page(token: String, query: String, limit: Int): Page {
        val suffix = buildString {
            append("messages?maxResults=").append(limit.coerceIn(1, 20))
            if (query.isNotBlank()) append("&q=").append(enc(query))
        }
        val root = gmailRequest(token, "GET", suffix)
        val ids = (root["messages"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull }
            .orEmpty()
        return Page(ids.map { fetchMessage(token, it, full = false) })
    }

    private fun messageList(token: String, query: String, limit: Int): List<Mail> =
        page(token, query, limit).messages

    private fun fetchMessage(token: String, id: String, full: Boolean): Mail {
        val format = if (full) "full" else "metadata"
        val path = buildString {
            append("messages/").append(enc(id)).append("?format=").append(format)
            if (!full) {
                append("&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date")
                append("&metadataHeaders=List-Unsubscribe")
            }
        }
        val root = gmailRequest(token, "GET", path)
        val payload = root["payload"] as? JsonObject
        val headers = (payload?.get("headers") as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        fun header(name: String): String = headers.firstOrNull {
            it["name"]?.jsonPrimitive?.contentOrNull.equals(name, ignoreCase = true)
        }?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty()
        val labels = (root["labelIds"] as? JsonArray)?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
        val body = if (full) extractBody(payload) else ""
        return Mail(
            id = root["id"]?.jsonPrimitive?.contentOrNull ?: id,
            from = header("From"),
            subject = header("Subject"),
            date = header("Date"),
            snippet = root["snippet"]?.jsonPrimitive?.contentOrNull.orEmpty(),
            body = body,
            unread = "UNREAD" in labels,
            newsletter = header("List-Unsubscribe").isNotBlank(),
        )
    }

    private fun extractBody(payload: JsonObject?): String {
        if (payload == null) return ""
        val mime = payload["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
        val data = payload["body"]?.jsonObject?.get("data")?.jsonPrimitive?.contentOrNull
        if (!data.isNullOrBlank() && (mime.startsWith("text/plain") || mime.startsWith("text/html"))) {
            return decodeBody(data, mime.startsWith("text/html"))
        }
        val parts = payload["parts"] as? JsonArray ?: return ""
        for (part in parts) {
            val obj = part as? JsonObject ?: continue
            val partMime = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val partData = obj["body"]?.jsonObject?.get("data")?.jsonPrimitive?.contentOrNull
            if (!partData.isNullOrBlank() && (partMime.startsWith("text/plain") || partMime.startsWith("text/html"))) {
                return decodeBody(partData, partMime.startsWith("text/html"))
            }
            val nested = extractBody(obj)
            if (nested.isNotBlank()) return nested
        }
        return ""
    }

    private fun decodeBody(raw: String, html: Boolean): String {
        val bytes = runCatching { java.util.Base64.getUrlDecoder().decode(raw) }.getOrNull()
            ?: return ""
        val text = String(bytes, Charsets.UTF_8)
        if (!html) return text
        return text
            .replace(Regex("(?is)<(script|style).*?</\\1>"), " ")
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</p>"), "\n")
            .replace(Regex("(?s)<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace(Regex("[ \\t]+"), " ")
            .trim()
    }

    private class GmailHttpError(val status: Int, val detail: String) : Exception()

    private fun gmailRequest(token: String, method: String, path: String): JsonObject {
        val url = URL("https://gmail.googleapis.com/gmail/v1/users/me/$path")
        val conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/json")
            if (method == "POST") {
                conn.doOutput = true
                conn.setRequestProperty("Content-Length", "0")
                conn.outputStream.use { }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (status !in 200..299) throw GmailHttpError(status, gmailError(text))
            return ModuleManifests.json.parseToJsonElement(text).jsonObject
        } finally {
            conn.disconnect()
        }
    }

    /** Short, token-free reason from Google's error body for the user-facing message. */
    private fun gmailError(raw: String): String {
        val message = runCatching {
            val root = ModuleManifests.json.parseToJsonElement(raw).jsonObject
            (root["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
                ?: root["error"]?.jsonPrimitive?.contentOrNull
        }.getOrNull()
        return (message ?: raw.ifBlank { "нет ответа" }).take(220)
    }

    /** Turns Google's raw error into the next step a person can actually take. */
    private fun gmailHint(error: GmailHttpError): String {
        val detail = error.detail.trim()
        return when {
            error.status == 401 -> "Подключите аккаунт Google заново."
            error.status == 403 && detail.contains("has not been used", ignoreCase = true) ->
                "Gmail API выключен в проекте Google Cloud. Включите его: " +
                    "https://console.cloud.google.com/apis/library/gmail.googleapis.com — кнопка «Включить Gmail API» есть в настройках модуля."
            error.status == 403 && detail.contains("insufficient", ignoreCase = true) ->
                "Google не выдал доступ к Gmail. Переподключите аккаунт и разрешите чтение почты."
            error.status == 403 ->
                "Gmail отклонил запрос: $detail. Проверьте Gmail API и Test users — ссылки в настройках модуля."
            error.status == 429 ->
                "Слишком много запросов к Gmail. Повторите через минуту."
            else -> "Gmail не выполнил запрос (HTTP ${error.status}): $detail"
        }
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun JsonObject.stringArg(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.intArg(name: String): Int? =
        (this[name] as? JsonPrimitive)?.content?.toIntOrNull()

    /** Accepts a real JSON array or the agent's serialized string form. */
    private fun JsonObject.arrayArg(name: String): List<String> {
        val element = this[name] ?: return emptyList()
        val array = when (element) {
            is JsonArray -> element
            is JsonPrimitive -> element.contentOrNull
                ?.let { runCatching { ModuleManifests.json.parseToJsonElement(it) as? JsonArray }.getOrNull() }
            else -> null
        } ?: return emptyList()
        return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.filter { it.isNotBlank() }
    }
}

class EntryPoint : ModuleFactory {
    override fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule = EmailModule(host.oauth, manifest)
}
