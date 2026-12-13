package dev.afina.modules.email

import dev.afina.core.integrations.*

import dev.afina.core.model.PermissionDecision
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Gmail reads and reversible changes. A preview is scoped to one owner and request. */
class EmailModule(
    private val oauth: OAuthService,
    override val manifest: ModuleManifest,
    host: ModuleHost,
) : BuiltinModule {
    private val mailbox = GmailMailbox(ModuleMailSeenStore(host, manifest.id))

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
        return mailbox.execute(token.token!!, userId, context, tool.name)
    }

    override suspend fun health(): ToolCallResult = ToolCallResult(true, "Gmail API")
}

/** The transport is replaceable in tests without real OAuth credentials or mailbox access. */
internal open class GmailMailbox(
    private val seenStore: MailSeenStore = MemoryMailSeenStore(),
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val proposals = MailProposals()

    fun execute(token: String, userId: String, context: ToolCallContext, tool: String): ToolCallResult {
        return try {
            when (tool) {
                "email.list" -> list(token, context.args)
                "email.summary" -> summary(token, userId, context)
                "email.cleanup", "email.delete" -> removal(token, context, tool, userId)
                "email.read" -> read(token, context.args)
                "email.mark_read" -> markRead(token, context.args)
                "email.untrash" -> trash(token, context.args.arrayArg("ids"), undo = true)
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

    // ------------------------------------------------------------------ reading

    private fun list(token: String, args: JsonObject): ToolCallResult {
        val limit = (args.intArg("limit") ?: 8).coerceIn(1, 20)
        val query = args.stringArg("query")?.trim().orEmpty()
        val messages = messageList(token, query, limit)
        if (messages.isEmpty()) return ToolCallResult(true, "Писем не найдено.", buildJsonObject { put("count", 0) })
        val text = "Найдено писем: ${messages.size}. Список на экране."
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
        }, displayText = numbered(messages), modelText = "Список на экране:\n" + numbered(messages, withIds = true))
    }

    private fun numbered(messages: List<Mail>, withIds: Boolean = false): String =
        messages.mapIndexed { index, mail ->
            val id = if (withIds) "[id=${mail.id}] " else ""
            val from = mail.from.ifBlank { "неизвестный" }.take(100)
            val subject = mail.subject.ifBlank { "(без темы)" }.take(200)
            "${index + 1}. $id$from — $subject (${mail.date.take(16)})"
        }.joinToString("\n")

    private data class LabelInfo(val unread: Int, val total: Int)

    private fun labelInfo(token: String, id: String): LabelInfo {
        val root = gmailRequest(token, "GET", "labels/${enc(id)}")
        return LabelInfo(
            unread = root["messagesUnread"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
            total = root["messagesTotal"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
        )
    }

    private fun summary(token: String, user: String, context: ToolCallContext): ToolCallResult {
        val zone = zoneOf(context.request?.timezone)
        val now = clock()
        val sinceArg = context.args.stringArg("since")?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        val sinceAt = if (sinceArg == null) null else {
            parseSince(sinceArg, now, zone)
                ?: return ToolCallResult.failure(
                    "invalid_args",
                    "Не понял период. Укажите, например, 24h, 3d, вчера или 2026-12-12.",
                )
        }
        val explicit = sinceAt != null
        val interactive = context.request != null
        val stored = seenStore.lastSeen(user)
        val firstRun = !explicit && stored <= 0L
        val baseline = sinceAt ?: stored

        // One search for unread plus cheap label counters. Gmail search is slow,
        // so the categories come from labels.get instead of six 100-id queries.
        val unreadCount = count(token, "is:unread")
        val spamLabel = labelInfo(token, "SPAM")
        if (unreadCount.value == 0) {
            val text = if (spamLabel.total > 0) {
                "Новых писем нет. Непрочитанных нет. В спаме: ${spamLabel.total}."
            } else {
                "Новых писем нет. Непрочитанных нет."
            }
            if (!explicit && interactive) seenStore.mark(user, now, emptyList())
            return ToolCallResult(true, text, buildJsonObject {
                put("unread", 0); put("important", 0); put("spam", spamLabel.total)
                put("newCount", 0); put("newMessages", buildJsonArray { })
                put("lastSeenAt", if (!explicit && interactive) now else stored)
            }, displayText = text)
        }
        val important = labelInfo(token, "IMPORTANT").unread
        val ads = labelInfo(token, "CATEGORY_PROMOTIONS").total
        val social = labelInfo(token, "CATEGORY_SOCIAL").total
        val updates = labelInfo(token, "CATEGORY_UPDATES").total
        val categories = buildList {
            if (ads > 0) add("реклама $ads")
            if (social > 0) add("соцсети $social")
            if (updates > 0) add("уведомления $updates")
            if (spamLabel.total > 0) add("спам ${spamLabel.total}")
        }

        if (firstRun) {
            val top = if (important > 0) {
                messageList(token, "is:unread is:important", 3)
            } else {
                messageList(token, "is:unread -category:promotions -category:social", 3)
            }
            val text = buildString {
                append("Непрочитанных: ${countText(unreadCount)}")
                if (important > 0) append(", важных: $important")
                append(".")
                if (top.isNotEmpty()) {
                    append(if (important > 0) " Главное: " else " Последние: ")
                    append(top.take(3).joinToString("; ") { "${shortFrom(it.from)}: ${it.subject}" })
                    append(".")
                }
            }
            if (!explicit && interactive) seenStore.mark(user, now, emptyList())
            return ToolCallResult(true, text, buildJsonObject {
                put("unread", unreadCount.value); put("important", important)
                put("ads", ads); put("social", social)
                put("updates", updates); put("spam", spamLabel.total)
                put("newCount", 0); put("firstRun", true); put("lastSeenAt", if (interactive) now else stored)
                put("latest", buildJsonArray {
                    top.forEach { add(buildJsonObject { put("id", it.id); put("subject", it.subject) }) }
                })
            }, displayText = buildString {
                append(
                    if (interactive) {
                        "Запомнил, что уже показал. Gmail-флаг «непрочитано» не меняю — письма остаются непрочитанными в Gmail.\n"
                    } else {
                        "Текущая почта. После проверки в диалоге буду показывать только новые письма.\n"
                    },
                )
                append("Непрочитанных: ${countText(unreadCount)}")
                if (important > 0) append(", важных: $important")
                append(".")
                if (categories.isNotEmpty()) append(" В почте: ${categories.joinToString(", ")}.")
                if (top.isNotEmpty()) append("\n").append(numbered(top))
            }, modelText = "$text\n" + numbered(top, withIds = true))
        }

        val seen = if (explicit) emptySet() else seenStore.seen(user)
        val (ids, more) = listIds(token, "is:unread after:${gmailAfter(baseline, zone)}", 20)
        val unseen = ids.filter { explicit || it !in seen }
        val shownIds = unseen.take(NEW_LIMIT)
        var failures = 0
        val mails = shownIds.mapNotNull { id ->
            try {
                fetchMessage(token, id, full = false)
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (_: Exception) {
                failures++
                null
            }
        }.filter { it.internalAt == 0L || it.internalAt >= baseline }
        val period = sinceLabel(sinceArg, baseline, now, zone)
        val totalNew = when {
            more -> 20
            unseen.size > shownIds.size -> unseen.size
            else -> mails.size
        }
        val totalNewText = if (more) "20+" else totalNew.toString()
        val totalNewWord = if (more) "новых писем" else plural(totalNew, "новое письмо", "новых письма", "новых писем")

        if (mails.isEmpty() && failures > 0) {
            return ToolCallResult.failure(
                "gmail_unavailable",
                "Есть новые письма, но не удалось загрузить их список. Повторите проверку.",
            )
        }

        if (mails.isEmpty()) {
            if (!explicit && interactive) seenStore.mark(user, now, ids)
            val text = buildString {
                append("Новых писем $period нет.")
                append(" Непрочитанных: ${countText(unreadCount)}")
                if (important > 0) append(", важных: $important")
                append(".")
                if (unreadCount.value > 0) append(" Это старые письма — покажу по запросу.")
            }
            return ToolCallResult(true, text, buildJsonObject {
                put("unread", unreadCount.value); put("important", important)
                put("ads", ads); put("social", social)
                put("updates", updates); put("spam", spamLabel.total)
                put("newCount", 0); put("lastSeenAt", if (!explicit && interactive) now else stored)
                put("newMessages", buildJsonArray { })
            }, displayText = buildString {
                append("Новых писем $period нет.\n")
                append("Непрочитанных: ${countText(unreadCount)}")
                if (important > 0) append(", важных: $important")
                append(".\nЭто старые письма: скажите «покажи непрочитанные», если нужно разобрать их.")
            })
        }

        val people = mails.count { fromPerson(it) }
        val text = buildString {
            append("${period.replaceFirstChar { it.uppercaseChar() }}: $totalNewText $totalNewWord.")
            if (people > 0) append(" От людей: $people.")
            append(" Непрочитанных: ${countText(unreadCount)}")
            if (important > 0) append(", важных: $important")
            append(".")
            append(" Главное: ")
            append(mails.take(3).joinToString("; ") { "${shortFrom(it.from)} — ${it.subject.take(60)}" })
            append(".")
            if (totalNew > mails.size) append(" Показаны последние ${mails.size}.")
            if (failures > 0) append(" Часть писем не удалось загрузить.")
        }
        val display = buildString {
            append("Новые письма: $totalNewText\n")
            append(numbered(mails))
            append("\nНепрочитанных: ${countText(unreadCount)}")
            if (important > 0) append(", важных: $important")
            append(".")
            if (totalNew > mails.size) append("\nПоказаны последние ${mails.size} из $totalNewText.")
        }
        if (!explicit && interactive && failures == 0) {
            val allShown = !more && shownIds.size == unseen.size
            if (allShown) {
                seenStore.mark(user, now, ids)
            } else {
                seenStore.mark(user, baseline, shownIds)
            }
        }
        return ToolCallResult(true, text, buildJsonObject {
            put("unread", unreadCount.value); put("important", important)
            put("ads", ads); put("social", social)
            put("updates", updates); put("spam", spamLabel.total)
            put("newCount", if (more) 20 else unseen.size)
            put("newMessages", buildJsonArray {
                mails.forEach { mail ->
                    add(buildJsonObject {
                        put("id", mail.id); put("from", mail.from)
                        put("subject", mail.subject); put("date", mail.date)
                    })
                }
            })
            put("lastSeenAt", if (!explicit && interactive && !more && totalNew <= mails.size) now else stored)
        }, displayText = display, modelText = buildString {
            append(text).append("\n")
            append(numbered(mails, withIds = true))
            append("\nВсего новых: $totalNewText.")
            if (explicit) append(" Это разовый период, отметка просмотра не сдвинута.")
        })
    }

    private fun listIds(token: String, query: String, limit: Int): Pair<List<String>, Boolean> {
        val root = gmailRequest(token, "GET", "messages?maxResults=$limit&q=${enc(query)}")
        val ids = (root["messages"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull }
            .orEmpty()
        val more = !root["nextPageToken"]?.jsonPrimitive?.contentOrNull.isNullOrBlank()
        return ids to more
    }

    private fun zoneOf(raw: String?): ZoneId =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { ZoneId.of(it) }.getOrNull() }
            ?: ZoneId.systemDefault()

    private fun parseSince(raw: String, now: Long, zone: ZoneId): Long? {
        val text = raw.trim().lowercase()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val relative = Regex("^(\\d+)\\s*([hdчд])$").find(text)
        if (relative != null) {
            val value = relative.groupValues[1].toLongOrNull() ?: return null
            val unit = relative.groupValues[2]
            val millis = if (unit == "h" || unit == "ч") 3_600_000L else 86_400_000L
            return now - value * millis
        }
        return when (text) {
            "today", "сегодня" -> today.atStartOfDay(zone).toInstant().toEpochMilli()
            "yesterday", "вчера" -> today.minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            "week", "неделя" -> now - 7 * 86_400_000L
            else -> runCatching {
                val date = when {
                    Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(text) -> LocalDate.parse(text)
                    Regex("^\\d{2}\\.\\d{2}\\.\\d{4}$").matches(text) ->
                        LocalDate.parse(text, DateTimeFormatter.ofPattern("dd.MM.yyyy"))
                    else -> return null
                }
                date.atStartOfDay(zone).toInstant().toEpochMilli()
            }.getOrNull()
        }
    }

    private fun sinceLabel(raw: String?, at: Long, now: Long, zone: ZoneId): String {
        if (raw == null) {
            val atDate = Instant.ofEpochMilli(at).atZone(zone)
            val nowDate = Instant.ofEpochMilli(now).atZone(zone)
            return when {
                atDate.toLocalDate() == nowDate.toLocalDate() ->
                    "с прошлой проверки (сегодня в ${atDate.format(DateTimeFormatter.ofPattern("HH:mm"))})"
                atDate.toLocalDate() == nowDate.toLocalDate().minusDays(1) -> "с прошлой проверки (вчера)"
                else -> "с прошлой проверки (${atDate.format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru")))})"
            }
        }
        val text = raw.trim().lowercase()
        val relative = Regex("^(\\d+)\\s*([hdчд])$").find(text)
        if (relative != null) {
            val value = relative.groupValues[1]
            return if (relative.groupValues[2] == "h" || relative.groupValues[2] == "ч") {
                "за последние $value ч"
            } else {
                "за последние $value дн."
            }
        }
        return when (text) {
            "today", "сегодня" -> "за сегодня"
            "yesterday", "вчера" -> "за вчера"
            "week", "неделя" -> "за неделю"
            else -> "с ${Instant.ofEpochMilli(at).atZone(zone).format(DateTimeFormatter.ofPattern("dd.MM"))}"
        }
    }

    /** Gmail's after: is date-granular; one extra day keeps the boundary safe. */
    private fun gmailAfter(at: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(at).atZone(zone).toLocalDate().minusDays(1)
            .format(DateTimeFormatter.ofPattern("yyyy/MM/dd"))

    private fun plural(n: Int, one: String, few: String, many: String): String = when {
        n % 10 == 1 && n % 100 != 11 -> one
        n % 10 in 2..4 && n % 100 !in 12..14 -> few
        else -> many
    }

    private fun fromPerson(mail: Mail): Boolean {
        if (mail.newsletter) return false
        val from = mail.from.lowercase()
        return AUTOMATED.none { it in from }
    }

    private fun shortFrom(from: String): String {
        val name = from.substringBefore('<').trim().trim('"')
        if (name.isNotBlank()) return name.take(40)
        return from.substringAfter('<').substringBefore('>').ifBlank { "неизвестный" }.take(40)
    }

    private fun countText(count: Count): String = count.value.toString() + if (count.capped) "+" else ""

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
        }, modelText = "[id=${message.id}]\n$text")
    }

    private fun markRead(token: String, args: JsonObject): ToolCallResult {
        val ids = args.arrayArg("ids").distinct()
        if (ids.size !in 1..20) return ToolCallResult.failure("invalid_args", "Выберите от 1 до 20 писем.")
        val done = mutableListOf<String>()
        for (id in ids) {
            val result = try {
                gmailRequest(
                    token, "POST", "messages/${enc(id)}/modify",
                    """{"removeLabelIds":["UNREAD"]}""",
                )
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (done.isEmpty()) throw e
                break
            }
            if (result.stringArg("id") != id) break
            done.add(id)
        }
        val count = done.size
        if (count != ids.size) {
            return ToolCallResult.failure(
                "partial_change",
                "Gmail отметил $count из ${ids.size} писем. Проверьте ящик перед повтором.",
            )
        }
        val text = "Отмечено прочитанными: $count."
        return ToolCallResult(true, text, buildJsonObject {
            put("count", count); put("ids", buildJsonArray { done.forEach { add(JsonPrimitive(it)) } })
        }, modelText = "$text\n" + done.mapIndexed { index, id -> "${index + 1}. [id=$id]" }.joinToString("\n"))
    }

    // ------------------------------------------------------ cleanup proposals

    private fun candidates(token: String, args: JsonObject): List<Mail> {
        val category = (args.stringArg("category") ?: "all").trim().lowercase()
        val limit = (args.intArg("limit") ?: 10).coerceIn(1, 20)
        val queries = when (category) {
            "spam" -> listOf("in:spam")
            "social" -> listOf("category:social in:inbox")
            "updates" -> listOf("category:updates in:inbox")
            "forums" -> listOf("category:forums in:inbox")
            "old" -> listOf("older_than:90d in:inbox -is:starred")
            "all" -> listOf("category:promotions in:inbox", "category:social in:inbox", "category:forums in:inbox", "in:spam")
            else -> listOf("category:promotions in:inbox")
        }
        val found = LinkedHashMap<String, Mail>()
        // Keep a wider pool than the requested page: receipts that Gmail files
        // under Promotions are dropped below, and the list must not shrink.
        val dropReceipts = category != "updates"
        val perQuery = if (queries.size == 1) minOf(limit * 2, 20) else minOf(limit, 5)
        for (query in queries) {
            if (found.size >= limit) break
            // Promotions are the main source for "all"; give them a full pool.
            val pool = if (queries.size > 1 && query.startsWith("category:promotions")) {
                minOf(limit * 2, 20)
            } else {
                perQuery
            }
            val page = page(token, query, pool)
            for (mail in page.messages) {
                if (dropReceipts && looksLikeReceipt(mail)) continue
                found.putIfAbsent(mail.id, mail)
            }
        }
        return found.values.take(limit)
    }

    /** Receipts, orders and delivery notices must never be cleaned up by default. */
    private fun looksLikeReceipt(mail: Mail): Boolean {
        val text = "${mail.subject} ${mail.from}".lowercase()
        return RECEIPT_MARKERS.any { it in text }
    }

    private companion object {
        const val NEW_LIMIT = 8
        val AUTOMATED = listOf(
            "no-reply", "noreply", "do_not_reply", "do-not-reply",
            "notification", "notify", "mailer", "newsletter", "robot", "automated",
        )
        val RECEIPT_MARKERS = listOf(
            " чек", "чек ", "чек№", "кассов", "квитанц", "заказ", "доставк", "выдач",
            "оплат", "платеж", "платёж", "счет", "счёт", "бронь", "бронир", "билет",
            "receipt", "your order", "order #", "invoice", "shipment", "tracking",
        )
    }

    private fun removal(token: String, context: ToolCallContext, tool: String, user: String): ToolCallResult {
        val args = context.args
        val ids = args.arrayArg("ids").distinct()
        val requestId = context.request?.requestId
        val proposalId = requestId ?: if (context.confirmed) {
            args.stringArg("proposalId").orEmpty()
        } else java.util.UUID.randomUUID().toString()
        // A direct API call must never consume a pending chat or voice action.
        val key = if (requestId == null) "direct:$proposalId" else "dialog:$requestId"
        if (context.confirmed) {
            val approved = proposals.consume(user, key, tool, ids)
                ?: return ToolCallResult.failure("proposal_expired", "Список изменился или устарел. Запросите новый список.")
            return trash(token, approved, undo = false)
        }
        val mails = if (tool == "email.cleanup") {
            candidates(token, args)
        } else {
            if (ids.size !in 1..20) return ToolCallResult.failure("invalid_args", "Выберите от 1 до 20 писем.")
            // A partial preview cannot authorize deletion of the missing messages.
            ids.map { id -> fetchMessage(token, id, full = false).also { require(it.id == id) } }
        }
        if (mails.isEmpty()) return ToolCallResult(true, "Ничего для удаления не нашлось.")
        if (!proposals.prepare(user, key, tool, mails.map { it.id })) {
            return ToolCallResult.failure("proposal_pending", "По этому запросу уже есть список для подтверждения.")
        }
        val prompt = "Переместить в Корзину? Писем: ${mails.size}.\n${numbered(mails)}"
        return ToolCallResult(
            ok = false,
            text = "К удалению выбрано писем: ${mails.size}. Подтвердите или отмените действие.",
            data = buildJsonObject {
                put("count", mails.size)
                if (requestId == null) put("proposalId", proposalId)
            },
            displayText = prompt,
            modelText = "Предложено перемещение в Корзину. Пока ничего не изменено.\n" + numbered(mails, withIds = true),
            needsConfirmation = true,
            confirmationPrompt = prompt,
        )
    }

    private fun trash(token: String, ids: List<String>, undo: Boolean): ToolCallResult {
        if (ids.size !in 1..20) return ToolCallResult.failure("invalid_args", "Выберите от 1 до 20 писем.")
        val action = if (undo) "untrash" else "trash"
        val done = mutableListOf<String>()
        for (id in ids) {
            val result = try {
                gmailRequest(token, "POST", "messages/${enc(id)}/$action")
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (done.isEmpty()) throw e
                break
            }
            if (result.stringArg("id") != id) break
            done.add(id)
        }
        val count = done.size
        if (count != ids.size) return ToolCallResult.failure("partial_change",
            "Gmail подтвердил изменение $count из ${ids.size} писем. Проверьте ящик перед повтором.")
        val text = if (undo) "Возвращено писем: $count." else "Перемещено в Корзину: $count."
        return ToolCallResult(true, text, buildJsonObject {
            put("count", count); put("ids", buildJsonArray { done.forEach { add(JsonPrimitive(it)) } })
        }, modelText = "$text\n" + done.mapIndexed { index, id -> "${index + 1}. [id=$id]" }.joinToString("\n"))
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
        val internalAt: Long = 0L,
    )

    private data class Page(val messages: List<Mail>)
    private data class Count(val value: Int, val capped: Boolean)

    private fun count(token: String, query: String): Count {
        val root = gmailRequest(token, "GET", "messages?maxResults=100&q=${enc(query)}")
        val size = (root["messages"] as? JsonArray)?.size ?: 0
        return Count(size, !root["nextPageToken"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
    }

    private fun page(token: String, query: String, limit: Int): Page {
        val suffix = buildString {
            append("messages?maxResults=").append(limit.coerceIn(1, 20))
            if (query.isNotBlank()) append("&q=").append(enc(query))
            if ("in:spam" in query || "in:trash" in query) append("&includeSpamTrash=true")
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
        }?.get("value")?.jsonPrimitive?.contentOrNull.orEmpty().replace('\n', ' ').replace('\r', ' ')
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
            internalAt = root["internalDate"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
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

    protected open fun gmailRequest(token: String, method: String, path: String, body: String = ""): JsonObject {
        val url = URL("https://gmail.googleapis.com/gmail/v1/users/me/$path")
        val conn = url.openConnection(Proxy.NO_PROXY) as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Accept", "application/json")
            if (method == "POST" || method == "PUT") {
                val bytes = body.toByteArray(Charsets.UTF_8)
                conn.doOutput = true
                if (body.isNotBlank()) conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                conn.setFixedLengthStreamingMode(bytes.size)
                conn.outputStream.use { it.write(bytes) }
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
    override fun create(host: ModuleHost, manifest: ModuleManifest): BuiltinModule = EmailModule(host.oauth, manifest, host)
}
