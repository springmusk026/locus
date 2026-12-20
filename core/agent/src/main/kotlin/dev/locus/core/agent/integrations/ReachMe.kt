package dev.locus.core.agent.integrations

import dev.locus.core.agent.ObjectSchema
import dev.locus.core.agent.Tool
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.ToolResult
import dev.locus.core.agent.home.SecretResolver
import dev.locus.core.agent.int
import dev.locus.core.agent.str
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import dev.locus.core.model.LocalNetwork
import io.ktor.client.HttpClient
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.coroutines.cancellation.CancellationException

/**
 * The user's own "reach me" channels: ntfy, Telegram, Gotify, a Matrix room and a webhook. A message goes to every channel the user
 * has set up, so `notify_me` stays one tool whatever they connect (the tool list is fixed per chat).
 * Each channel only ever reaches the user, so background tasks may use it.
 */
object ReachMe {
    /** One channel's result; [error] is null when it was delivered. Errors never contain the channel's secret. */
    data class Outcome(val channel: String, val error: String?)

    /** The channel names [Outcome.channel] uses; the outbox stores these, never a channel's credentials. */
    const val NTFY = "ntfy"
    const val TELEGRAM = "Telegram"
    const val GOTIFY = "Gotify"
    const val MATRIX = "Matrix"
    const val WEBHOOK = "Webhook"

    /**
     * Sends to every configured channel; an empty list means none is set up. [only] limits it to those channel names
     * (the outbox retrying one channel); null sends to all of them.
     */
    suspend fun send(
        http: HttpClient,
        secrets: SecretResolver,
        title: String?,
        message: String,
        priority: Int? = null,
        click: String? = null,
        pause: suspend (Long) -> Unit = Telegram.realPause,
        now: () -> Long = System::currentTimeMillis,
        only: Set<String>? = null,
    ): List<Outcome> {
        val outcomes = mutableListOf<Outcome>()
        fun wanted(channel: String) = only == null || channel in only
        val silent = priority != null && priority <= 2
        if (wanted(NTFY)) {
            secrets.resolve(Integrations.ntfy.secret)?.let(Ntfy::parse)?.let { target ->
                outcomes += attempt(NTFY, listOfNotNull(target.url, target.token)) { Ntfy.publish(http, target, title, message, priority, click) }
            }
        }
        if (wanted(TELEGRAM)) {
            secrets.resolve(Integrations.telegram.secret)?.let(Telegram::parse)?.let { target ->
                outcomes += attempt(TELEGRAM, listOf(target.token)) {
                    Telegram.send(http, target, title, message, silent = silent, click = click, pause = pause)
                }
            }
        }
        if (wanted(GOTIFY)) {
            secrets.resolve(Integrations.gotify.secret)?.let(Gotify::parse)?.let { target ->
                outcomes += attempt(GOTIFY, listOf(target.url, target.token)) { Gotify.publish(http, target, title, message, priority, click) }
            }
        }
        if (wanted(MATRIX)) {
            secrets.resolve(Integrations.matrix.secret)?.let(Matrix::parse)?.let { target ->
                outcomes += attempt(MATRIX, listOf(target.url, target.token, target.roomId)) {
                    Matrix.send(http, target, title, message, silent = silent, click = click, pause = pause)
                }
            }
        }
        if (wanted(WEBHOOK)) {
            secrets.resolve(Integrations.webhook.secret)?.let(Webhook::parse)?.let { target ->
                outcomes += attempt(WEBHOOK, listOfNotNull(target.url, target.secret)) { Webhook.send(http, target, title, message, priority, click, now) }
            }
        }
        return outcomes
    }

    private suspend fun attempt(channel: String, secrets: List<String>, block: suspend () -> Unit): Outcome = try {
        block()
        Outcome(channel, null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        var reason = e.message ?: e::class.simpleName.orEmpty()
        secrets.filter { it.length >= 6 }.forEach { reason = reason.replace(it, "<secret>") }
        Outcome(channel, Telegram.scrub(reason, null).take(300))
    }
}

internal class NotifyMe(private val http: HttpClient, private val secrets: SecretResolver) : Tool {
    override val risk = ToolRisk.NETWORK
    override val defaultPolicy = ToolPolicy.ALLOW
    override val spec = ToolSpec(
        "notify_me",
        "Send the user a notification on their own channels (ntfy push and/or a Telegram bot, whichever they set up; reaches their other devices too). " +
            "Use for results of long or background work, not for chatting. Markdown is allowed; keep it short.",
        ObjectSchema()
            .string("message", "The notification text.")
            .string("title", "Short title.", required = false)
            .integer("priority", "1 (min) to 5 (urgent). Default 3.")
            .string("click", "A link to open when the notification is tapped.", required = false)
            .build(),
    )

    override fun describe(args: JsonObject) =
        "Notify you: ${args.str("title") ?: args.str("message")?.take(60)}" +
            (NotificationLinks.click(args)?.let { link -> " (link to ${LocalNetwork.plainHostOf(link) ?: "an address it chose"})" } ?: "")

    /** Only ever reaches the user's own channels, so background (read-only) tasks may use it; its links are checked as addresses (Taint). */
    override suspend fun isObservation(args: JsonObject) = true

    override fun links(args: JsonObject) = NotificationLinks.of(args)

    override fun withoutLinks(args: JsonObject, links: Set<String>) = NotificationLinks.without(args, links)

    override suspend fun execute(args: JsonObject): ToolResult {
        val outcomes = ReachMe.send(http, secrets, args.str("title"), args.str("message").orEmpty(), args.int("priority"), args.str("click"))
        if (outcomes.isEmpty()) {
            throw ToolException("Notifications need a channel. Ask the user to set up ntfy, Telegram, Gotify, Matrix or a webhook in Settings → Integrations.")
        }
        val sent = outcomes.filter { it.error == null }.map { it.channel }
        val failed = outcomes.filter { it.error != null }.joinToString(" ") { "${it.channel} failed: ${it.error}" }
        if (sent.isEmpty()) throw ToolException(failed)
        val names = if (sent.size <= 2) sent.joinToString(" and ") else sent.dropLast(1).joinToString(", ") + " and " + sent.last()
        return ToolResult("Sent to $names." + if (failed.isNotEmpty()) " $failed" else "")
    }
}

/**
 * The links a notification carries: its tap target (`click`) and the web links in its title and text, which
 * the channels show as links (Markdown, Matrix's HTML) and the user's apps may open or preview. Each is an
 * address like any other the agent opens, for the taint and disclosure rules (docs/design/taint.md,
 * "Notification links").
 */
internal object NotificationLinks {
    /** A web link in the text, up to a space or the next link: no channel links further than that. */
    private val LINK = Regex("https?://(?:(?!https?://)\\S)+", RegexOption.IGNORE_CASE)

    /** Punctuation that ends a sentence or closes Markdown after a link; not part of the address checked. */
    private const val TRAILING = ".,;:!?)]}>'\"*_~`"

    private val TEXT = setOf("title", "message")

    /** What stands where a link was taken out: plain text no channel shows as a link. */
    const val REMOVED = "[link removed]"

    /** The tap target, when it's a web link the channels would use. */
    fun click(args: JsonObject): String? =
        args.str("click")?.trim()?.takeIf { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }

    /** Every link [args] carries, tap target first. */
    fun of(args: JsonObject): List<String> =
        listOfNotNull(click(args)) + TEXT.flatMap { key -> LINK.findAll(args.str(key).orEmpty()).map { address(it.value) }.toList() }

    /** [args] without [links]: no tap target if it's one of them, and [REMOVED] in the text where one was. */
    fun without(args: JsonObject, links: Set<String>): JsonObject = JsonObject(
        buildMap {
            args.forEach { (key, value) ->
                when {
                    key == "click" && click(args) in links -> Unit
                    key in TEXT && value is JsonPrimitive && value.isString -> put(key, JsonPrimitive(LINK.replace(value.content) { m -> removed(m.value, links) }))
                    else -> put(key, value)
                }
            }
        },
    )

    private fun removed(found: String, links: Set<String>): String {
        val link = address(found)
        return if (link in links) REMOVED + found.removePrefix(link) else found
    }

    private fun address(found: String) = found.trimEnd(*TRAILING.toCharArray())
}
