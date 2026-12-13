package dev.afina.modules.email

import dev.afina.core.integrations.*

import dev.afina.core.model.PermissionDecision
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder

/**
 * First-party Gmail module (Google first). Reading, summary, search and trash
 * only: sending mail is explicitly out of scope (ТЗ §16.4).
 */
class EmailModule(
    private val oauth: OAuthService,
    override val manifest: ModuleManifest,
) : BuiltinModule {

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
                "email.read" -> read(token.token!!, context.args)
                "email.delete" -> trash(token.token!!, context.args, undo = false)
                "email.untrash" -> trash(token.token!!, context.args, undo = true)
                else -> ToolCallResult.failure("unknown_tool", "Неизвестный инструмент почты.")
            }
        } catch (e: java.util.concurrent.CancellationException) {
            throw e
        } catch (e: GmailHttpError) {
            if (e.status == 401) ToolCallResult.failure("unauthorized", "Подключите аккаунт Google заново.")
            else ToolCallResult.failure("gmail_http_error", "Gmail не выполнил запрос (HTTP ${e.status}): ${e.detail}")
        } catch (_: Exception) {
            ToolCallResult.failure("module_error", "Не удалось получить ответ Gmail. Проверьте соединение и обновите список.")
        }
    }

    override suspend fun health(): ToolCallResult = ToolCallResult(true, "Gmail API")

    private fun list(token: String, args: JsonObject): ToolCallResult {
        val limit = (args.intArg("limit") ?: 8).coerceIn(1, 20)
        val query = args.stringArg("query")?.trim().orEmpty()
        val messages = messageList(token, query, limit)
        val text = if (messages.isEmpty()) "Писем не найдено." else messages.joinToString("\n") { m ->
            "— ${m.from.ifBlank { "неизвестный" }}: ${m.subject.ifBlank { "(без темы)" } } (${m.date.take(16)})"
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
        })
    }

    private fun summary(token: String): ToolCallResult {
        val unread = messageList(token, "is:unread", 5)
        val latest = messageList(token, "", 3)
        val text = buildString {
            append("Непрочитанных: ${unread.size}${if (unread.size >= 5) "+" else ""}.")
            if (unread.isNotEmpty()) {
                append(" Главное: ")
                append(unread.take(3).joinToString("; ") { "${it.from}: ${it.subject}" })
                append(".")
            } else if (latest.isNotEmpty()) {
                append(" Последние: ")
                append(latest.take(2).joinToString("; ") { "${it.from}: ${it.subject}" })
                append(".")
            }
        }
        return ToolCallResult(true, text, buildJsonObject {
            put("unread", unread.size)
            put("latest", buildJsonArray {
                latest.forEach { add(buildJsonObject { put("id", it.id); put("subject", it.subject) }) }
            })
        })
    }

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

    private fun trash(token: String, args: JsonObject, undo: Boolean): ToolCallResult {
        val ids = (args["ids"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        if (ids.isEmpty()) return ToolCallResult.failure("invalid_args", "Не указаны письма.")
        if (ids.size > 20) return ToolCallResult.failure("invalid_args", "Выберите до 20 писем.")
        val action = if (undo) "untrash" else "trash"
        var count = 0
        for (id in ids) {
            val result = gmailRequest(token, "POST", "messages/${enc(id)}/$action")
            if (result.containsKey("id") || result.containsKey("labelIds")) count++
        }
        if (count != ids.size) return ToolCallResult.failure("partial_change", "Изменены не все письма. Обновите список.")
        val text = if (undo) "Возвращено писем: $count." else "Удалено в Корзину: $count. Undo доступен."
        return ToolCallResult(true, text, buildJsonObject {
            put("count", count); put("ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
        })
    }

    private data class Mail(
        val id: String,
        val from: String,
        val subject: String,
        val date: String,
        val snippet: String,
        val body: String,
        val unread: Boolean,
    )

    private fun messageList(token: String, query: String, limit: Int): List<Mail> {
        val suffix = buildString {
            append("messages?maxResults=").append(limit)
            if (query.isNotBlank()) append("&q=").append(enc(query))
        }
        val root = gmailRequest(token, "GET", suffix)
        val ids = (root["messages"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull }
            .orEmpty()
        return ids.map { fetchMessage(token, it, full = false) }
    }

    private fun fetchMessage(token: String, id: String, full: Boolean): Mail {
        val format = if (full) "full" else "metadata"
        val path = buildString {
            append("messages/").append(enc(id)).append("?format=").append(format)
            if (!full) append("&metadataHeaders=From&metadataHeaders=Subject&metadataHeaders=Date")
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

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")

    private fun JsonObject.stringArg(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun JsonObject.intArg(name: String): Int? =
        (this[name] as? JsonPrimitive)?.content?.toIntOrNull()
}

class EntryPoint : ModuleFactory {
    override fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule = EmailModule(host.oauth, manifest)
}
