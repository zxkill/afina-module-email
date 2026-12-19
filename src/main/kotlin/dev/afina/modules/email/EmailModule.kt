package dev.afina.modules.email

import dev.afina.core.integrations.*

import dev.afina.core.model.PermissionDecision
import kotlinx.serialization.json.*
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/** Gmail reads and reversible changes. A preview is scoped to one owner and request. */
class EmailModule(
    private val oauth: OAuthService,
    override val manifest: ModuleManifest,
    host: ModuleHost,
) : BuiltinModule, FeedProvider {
    private val mailbox = GmailMailbox(
        seenStore = ModuleMailSeenStore(host, manifest.id),
        proposals = MailProposals(storageFor = { user -> host.storage(manifest.id, user) }),
    )

    override val feedId: String = "mail"
    override val readTool: String = "email.summary"

    /**
     * Read-only projection for another module. Unlike `email.summary`, this
     * never moves the "shown" checkpoint and never writes to Gmail.
     */
    override fun fetch(user: String, since: Long, ref: String?): List<FeedEntry>? {
        if (!oauth.isAuthorized(user, manifest.id)) return null
        val outcome = runCatching { kotlinx.coroutines.runBlocking { oauth.token(user, manifest) } }.getOrNull()
            ?: return null
        val token = outcome.token ?: return null
        return mailbox.feed(token, since, ref)
    }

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
    private val proposals: MailProposals = MailProposals(),
) {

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

    /**
     * Owner-scoped projection of unread important mail for another module.
     * It does not touch `seenStore` or any Gmail label. Returns null when the
     * source is unavailable so callers can report a partial failure.
     */
    fun feed(token: String, since: Long, ref: String?): List<FeedEntry>? {
        if (since < 0) return null
        return try {
            if (ref != null) {
                if (!FEED_REF.matches(ref)) return emptyList()
                // A fresh read by ref must not trust the short metadata cache:
                // a message may have been read or re-labelled a second ago.
                val mail = fetchMessage(token, ref, full = false)
                if (!feedable(mail, since)) return emptyList()
                listOf(feedEntry(mail))
            } else {
                val (ids, _) = listIds(token, "is:unread is:important after:${since / 1000}", FEED_LIMIT)
                if (ids.isEmpty()) return emptyList()
                val results = parallelMap(ids) { id -> attempt { fetchMessage(token, id, full = false) } }
                throwFatal(results)
                if (results.all { it.isFailure }) return null
                results.mapNotNull { it.getOrNull() }
                    .filter { feedable(it, since) }
                    .distinctBy { it.id }
                    .sortedByDescending { it.internalAt }
                    .take(FEED_LIMIT)
                    .map(::feedEntry)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun feedable(mail: Mail, since: Long) =
        mail.unread && mail.important && mail.internalAt > 0L && mail.internalAt >= since

    private fun feedEntry(mail: Mail): FeedEntry {
        val from = mail.from.trim().takeIf { it.isNotBlank() }?.let(::shortFrom)
        val subject = mail.subject.trim().ifBlank { "(без темы)" }
        val text = listOfNotNull(from, subject).joinToString(" — ")
            .replace('\n', ' ').replace('\r', ' ').take(400)
        return FeedEntry(mail.id, text, mail.internalAt, topic = "morning", important = true, personal = true)
    }

    private fun list(token: String, args: JsonObject): ToolCallResult {
        val limit = (args.intArg("limit") ?: 8).coerceIn(1, 20)
        val query = args.stringArg("query")?.trim().orEmpty()
        val page = page(token, query, limit)
        val messages = page.messages
        if (messages.isEmpty()) return ToolCallResult(true, "Писем не найдено.", buildJsonObject { put("count", 0) })
        val note = if (page.failed > 0) " Не удалось загрузить: ${page.failed}." else ""
        val text = "Найдено писем: ${messages.size}. Список на экране.$note"
        return ToolCallResult(true, text, buildJsonObject {
            put("count", messages.size)
            if (page.failed > 0) put("failed", page.failed)
            put("messages", buildJsonArray {
                messages.forEach { m ->
                    add(buildJsonObject {
                        put("id", m.id); put("from", m.from); put("subject", m.subject)
                        put("date", m.date); put("snippet", m.snippet); put("unread", m.unread)
                    })
                }
            })
        }, displayText = numbered(messages) + if (page.failed > 0) "\nНе удалось загрузить: ${page.failed}." else "",
            modelText = "Список на экране:\n" + numbered(messages, withIds = true) + if (page.failed > 0) "\nНе удалось загрузить: ${page.failed}." else "")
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
        val account = accountKey(context)
        val stored = seenStore.lastSeen(user, account)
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
            if (!explicit && interactive) seenStore.mark(user, account, now, emptyList())
            return ToolCallResult(true, text, buildJsonObject {
                put("unread", 0); put("important", 0); put("spam", spamLabel.total)
                put("newCount", 0); put("newMessages", buildJsonArray { })
                put("lastSeenAt", if (!explicit && interactive) now else stored)
            }, displayText = text)
        }
        val labels = parallelMap(
            listOf("IMPORTANT", "CATEGORY_PROMOTIONS", "CATEGORY_SOCIAL", "CATEGORY_UPDATES"),
        ) { labelInfo(token, it) }
        val important = labels[0].unread
        val ads = labels[1].total
        val social = labels[2].total
        val updates = labels[3].total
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
                append(". Список на экране.")
            }
            if (!explicit && interactive) seenStore.mark(user, account, now, emptyList())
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

        val seen = if (explicit) emptySet() else seenStore.seen(user, account)
        val (ids, more) = listIds(token, "is:unread after:${gmailAfter(baseline, zone)}", 20)
        val unseen = ids.filter { explicit || it !in seen }
        val shownIds = unseen.take(NEW_LIMIT)
        val fetched = parallelMap(shownIds) { id -> attempt { fetchMetadata(token, id) } }
        throwFatal(fetched)
        val failures = fetched.count { it.isFailure }
        val mails = fetched.mapNotNull { it.getOrNull() }
            .filter { it.internalAt == 0L || it.internalAt >= baseline }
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
            if (!explicit && interactive) seenStore.mark(user, account, now, ids)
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

        val text = buildString {
            append("${period.replaceFirstChar { it.uppercaseChar() }}: $totalNewText $totalNewWord.")
            append(" Непрочитанных: ${countText(unreadCount)}")
            if (important > 0) append(", важных: $important")
            append(". Список на экране.")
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
                seenStore.mark(user, account, now, ids)
            } else {
                seenStore.mark(user, account, baseline, shownIds)
            }
        }
        return ToolCallResult(true, text, buildJsonObject {
            put("unread", unreadCount.value); put("important", important)
            put("ads", ads); put("social", social)
            put("updates", updates); put("spam", spamLabel.total)
            put("newCount", totalNew)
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

    private fun listIds(token: String, query: String, limit: Int, includeSpamTrash: Boolean = false): Pair<List<String>, Boolean> {
        val suffix = buildString {
            append("messages?maxResults=").append(limit.coerceIn(1, 20))
            if (query.isNotBlank()) append("&q=").append(enc(query))
            if (includeSpamTrash) append("&includeSpamTrash=true")
        }
        val root = gmailRequest(token, "GET", suffix)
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
        val body = message.body.take(4000)
        val text = buildString {
            append("От: ${message.from}\n")
            append("Тема: ${message.subject}\n")
            append("Дата: ${message.date}\n\n")
            append(body)
        }
        val short = "Письмо от ${shortFrom(message.from)}: ${message.subject.ifBlank { "без темы" }}. Полный текст на экране."
        return ToolCallResult(true, short, buildJsonObject {
            put("id", message.id); put("from", message.from); put("subject", message.subject)
        }, displayText = text, modelText = "[id=${message.id}]\n$text")
    }

    private fun markRead(token: String, args: JsonObject): ToolCallResult {
        val ids = args.arrayArg("ids").distinct()
        if (ids.size !in 1..20) return ToolCallResult.failure("invalid_args", "Выберите от 1 до 20 писем.")
        val body = buildJsonObject {
            put("ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
            put("removeLabelIds", buildJsonArray { add(JsonPrimitive("UNREAD")) })
        }.toString()
        gmailRequest(token, "POST", "messages/batchModify", body)
        ids.forEach { invalidateMetadata(it) }
        val text = "Готово, я отметила прочитанными: ${ids.size}."
        return ToolCallResult(true, text, buildJsonObject {
            put("count", ids.size); put("ids", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } })
        }, modelText = "$text\n" + ids.mapIndexed { index, id -> "${index + 1}. [id=$id]" }.joinToString("\n"))
    }

    // ------------------------------------------------------ cleanup proposals

    private fun candidates(token: String, args: JsonObject): List<Mail> {
        val category = (args.stringArg("category") ?: "all").trim().lowercase()
        val limit = (args.intArg("limit") ?: 10).coerceIn(1, 20)
        val categoryQueries = when (category) {
            "spam" -> listOf("in:spam")
            "social" -> listOf("category:social in:inbox")
            "updates" -> listOf("category:updates in:inbox")
            "forums" -> listOf("category:forums in:inbox")
            "old" -> listOf("older_than:90d in:inbox -is:starred")
            "all" -> listOf("category:promotions in:inbox", "category:social in:inbox", "category:forums in:inbox", "in:spam")
            else -> listOf("category:promotions in:inbox")
        }
        val filter = buildList {
            args.stringArg("query")?.trim()?.takeIf { it.isNotBlank() }?.let { add(it) }
            args.stringArg("from")?.trim()?.takeIf { it.isNotBlank() }?.let { add(fromQuery(it)) }
        }.joinToString(" ")
        val queries = if (filter.isNotBlank()) {
            val base = if (category == "all") "" else categoryQueries.first()
            listOf(listOf(filter, base).filter { it.isNotBlank() }.joinToString(" "))
        } else {
            categoryQueries
        }
        // Keep a wider pool than the requested page: receipts that Gmail files
        // under Promotions are dropped below, and the list must not shrink.
        val dropReceipts = category != "updates"
        val perQuery = if (queries.size == 1) minOf(limit * 2, 20) else minOf(limit, 5)
        val jobs = queries.map { query ->
            // Promotions are the main source for "all"; give them a full pool.
            val pool = if (queries.size > 1 && query.startsWith("category:promotions")) {
                minOf(limit * 2, 20)
            } else {
                perQuery
            }
            query to pool
        }
        val idLists = parallelMap(jobs) { (query, pool) ->
            listIds(token, query, pool, includeSpamTrash = "in:spam" in query || "in:trash" in query).first
        }
        val allIds = LinkedHashSet<String>()
        idLists.forEach { ids -> allIds.addAll(ids) }
        val fetched = parallelMap(allIds.toList()) { id -> attempt { fetchMetadata(token, id) } }
        throwFatal(fetched)
        val found = LinkedHashMap<String, Mail>()
        for (result in fetched) {
            val mail = result.getOrNull() ?: continue
            if (dropReceipts && looksLikeReceipt(mail)) continue
            found.putIfAbsent(mail.id, mail)
        }
        return found.values.sortedByDescending { it.internalAt }.take(limit)
    }

    private fun fromQuery(value: String): String {
        val clean = value.trim().replace("\"", "")
        if (clean.startsWith("from:", ignoreCase = true)) return clean
        return if (clean.any { it.isWhitespace() }) "from:\"$clean\"" else "from:$clean"
    }

    /** Receipts, orders and delivery notices must never be cleaned up by default. */
    private fun looksLikeReceipt(mail: Mail): Boolean {
        val text = "${mail.subject} ${mail.from}".lowercase()
        return RECEIPT_MARKERS.any { it in text }
    }

    private companion object {
        const val NEW_LIMIT = 8
        const val FEED_LIMIT = 8
        val FEED_REF = Regex("^[A-Za-z0-9_-]{1,80}$")
        const val CACHE_LIMIT = 200
        const val CACHE_TTL = 120_000L
        const val PARALLEL = 8
        const val BODY_LIMIT = 200_000
        val pool: ExecutorService = Executors.newFixedThreadPool(PARALLEL, object : ThreadFactory {
            private val counter = AtomicInteger(1)
            override fun newThread(r: Runnable): Thread =
                Thread(r, "afina-email-${counter.getAndIncrement()}").apply { isDaemon = true }
        })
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
            val fetched = parallelMap(ids) { id ->
                attempt { fetchMetadata(token, id).also { require(it.id == id) } }
            }
            throwFatal(fetched)
            val failed = fetched.count { it.isFailure }
            if (failed > 0) {
                return ToolCallResult.failure(
                    "gmail_unavailable",
                    "Не удалось загрузить $failed из ${ids.size} писем. Повторите команду.",
                )
            }
            fetched.map { it.getOrThrow() }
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
        val results = parallelMap(ids) { id ->
            attempt {
                val result = gmailRequest(token, "POST", "messages/${enc(id)}/$action")
                result.stringArg("id") == id
            }
        }
        val done = ids.filterIndexed { index, _ -> results[index].getOrNull() == true }
        val fatal = results.firstNotNullOfOrNull { result ->
            (result.exceptionOrNull() as? GmailHttpError)?.takeIf { it.status == 401 || it.status == 403 }
        }
        if (done.isEmpty() && fatal != null) throw fatal
        done.forEach { invalidateMetadata(it) }
        val count = done.size
        if (count != ids.size) return ToolCallResult.failure("partial_change",
            "Gmail подтвердил изменение $count из ${ids.size} писем. Проверьте ящик перед повтором.")
        val text = if (undo) {
            "Готово, я вернула $count ${plural(count, "письмо", "письма", "писем")} из Корзины."
        } else {
            "Готово, я удалила $count ${plural(count, "письмо", "письма", "писем")}."
        }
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
        val important: Boolean = false,
    )

    private data class Page(val messages: List<Mail>, val failed: Int = 0)
    private data class Count(val value: Int, val capped: Boolean)
    private data class CachedMail(val mail: Mail, val at: Long)

    private val metadataCache = object : LinkedHashMap<String, CachedMail>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedMail>?): Boolean = size > CACHE_LIMIT
    }
    private val cacheLock = Any()

    private fun cachedMetadata(id: String): Mail? = synchronized(cacheLock) {
        val hit = metadataCache[id] ?: return null
        if (clock() - hit.at > CACHE_TTL) {
            metadataCache.remove(id)
            null
        } else {
            hit.mail
        }
    }

    private fun rememberMetadata(mail: Mail) {
        synchronized(cacheLock) { metadataCache[mail.id] = CachedMail(mail, clock()) }
    }

    private fun invalidateMetadata(id: String) {
        synchronized(cacheLock) { metadataCache.remove(id) }
    }

    private fun fetchMetadata(token: String, id: String): Mail =
        cachedMetadata(id) ?: fetchMessage(token, id, full = false).also { rememberMetadata(it) }

    private fun <T, R> parallelMap(items: List<T>, transform: (T) -> R): List<R> {
        if (items.size <= 1) return items.map(transform)
        val futures = items.map { item -> pool.submit(Callable { transform(item) }) }
        return futures.map { future ->
            try {
                future.get()
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw e
            }
        }
    }

    private fun <T> attempt(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: java.util.concurrent.CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

    private fun throwFatal(results: List<Result<*>>) {
        results.firstNotNullOfOrNull { result ->
            (result.exceptionOrNull() as? GmailHttpError)?.takeIf { it.status == 401 || it.status == 403 }
        }?.let { throw it }
    }

    private fun accountKey(context: ToolCallContext): String {
        val refresh = context.secrets?.get("refreshToken")?.jsonPrimitive?.contentOrNull.orEmpty()
        if (refresh.isBlank()) return "default"
        val digest = MessageDigest.getInstance("SHA-256").digest(refresh.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun count(token: String, query: String): Count {
        val root = gmailRequest(token, "GET", "messages?maxResults=100&q=${enc(query)}")
        val size = (root["messages"] as? JsonArray)?.size ?: 0
        return Count(size, !root["nextPageToken"]?.jsonPrimitive?.contentOrNull.isNullOrBlank())
    }

    private fun page(token: String, query: String, limit: Int): Page {
        val (ids, _) = listIds(token, query, limit, includeSpamTrash = "in:spam" in query || "in:trash" in query)
        if (ids.isEmpty()) return Page(emptyList())
        val results = parallelMap(ids) { id -> attempt { fetchMetadata(token, id) } }
        throwFatal(results)
        val failed = results.count { it.isFailure }
        val messages = results.mapNotNull { it.getOrNull() }
        if (messages.isEmpty() && failed > 0) {
            throw results.first { it.isFailure }.exceptionOrNull() ?: IllegalStateException("Gmail metadata failed")
        }
        return Page(messages, failed)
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
            important = "IMPORTANT" in labels,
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
        if (!html) return text.take(BODY_LIMIT)
        return text.take(BODY_LIMIT)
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
        var ok = false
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
            // 204 No Content (e.g. messages.batchModify) has an empty body.
            if (text.isBlank()) {
                ok = true
                return JsonObject(emptyMap<String, JsonElement>())
            }
            val parsed = ModuleManifests.json.parseToJsonElement(text).jsonObject
            ok = true
            return parsed
        } finally {
            // Keep successful connections in the JVM keep-alive pool; close only
            // failed ones so half-read sockets are not reused.
            if (!ok) conn.disconnect()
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
