package dev.locus.core.data.mcp

import dev.locus.core.agent.ApprovalScope
import dev.locus.core.agent.home.Connector
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ExactCall
import dev.locus.core.model.HiddenText
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest

/**
 * "This connector tool with exactly these values", which an approval card may offer to remember
 * (docs/design/remembered-approvals.md, "A connector call with exactly these values"). Decides which calls
 * can be remembered at all; everything else about a rule is the same as for other tools.
 */
internal object McpExactCalls {
    /** Longer arguments aren't read to the end on a card, so they can't be remembered. */
    const val MAX_ARGUMENTS = 300

    /** What a call may do to be remembered, as a whole word of the tool's name. */
    private val HARMLESS = setOf(
        "get", "list", "read", "search", "find", "fetch", "show", "view", "describe",
        "add", "append", "create", "insert", "log", "save", "set", "update", "turn",
    )

    /**
     * Anywhere in a word of the name, it pays, orders, books, sends, publishes, tells other people, gives access or runs
     * something. Locus's own tools for these ask every time, so a connector's do too, whatever its hints say. Kept wide: a
     * harmless tool caught by it ("notebook") only asks each time, as before.
     */
    private val EVERY_TIME = listOf(
        "pay", "invoic", "bill", "charg", "refund", "price", "coupon", "expens", "disput", "transfer", "transact", "withdraw", "deposit",
        "fund", "bank", "wallet", "purchas", "buy", "order", "cart", "checkout", "ship", "subscri", "donat", "sell", "trade",
        "book", "reserv", "schedul", "event", "meeting", "appointment",
        "send", "mail", "forward", "messag", "chat", "sms", "dm", "call", "notif", "repl", "comment", "react", "post", "publish", "tweet",
        "status", "issue", "ticket", "invit", "webhook",
        "share", "sharing", "grant", "access", "permission", "role", "member", "collaborat", "password", "secret", "token", "filter",
        "submit", "deploy", "releas", "merg", "pull", "push", "approv", "sign", "exec", "run", "invok", "trigger", "eval",
    )

    /**
     * Whether a call of a tool named [name] with this [risk] may be remembered: one that reads, or one whose server says it
     * adds without deleting, and only where the name says something harmless and nothing of [EVERY_TIME]. Never one that may
     * delete, gives no hint or isn't listed.
     */
    fun allowed(name: String, risk: McpToolRisk): Boolean {
        val words = McpToolRisk.words(name)
        return (risk == McpToolRisk.READ || risk == McpToolRisk.ADDITIVE) &&
            words.any { it in HARMLESS } && words.none { word -> EVERY_TIME.any { it in word } }
    }

    /**
     * The scope of calling [tool] on [connector] with [arguments], named [label] on the card; null where the card couldn't
     * show the values as they are: too long, with characters nobody sees, or holding a key ([scrub] changes them).
     */
    fun scope(connector: Connector, tool: Tool, arguments: JsonObject, label: String, scrub: (String) -> String): ApprovalScope? {
        val sorted = McpPinning.canonical(arguments) as JsonObject
        val text = sorted.toString()
        val plain = text.length <= MAX_ARGUMENTS && HiddenText.clean(text).removed == 0 && text.none(::unseen) && scrub(text) == text
        if (!plain) return null
        val call = ExactCall(connector.id, serverOf(connector), tool.name, McpToolDef.of(tool).hash, sorted)
        return ApprovalScope(CALL, ApprovalScopeKind.VALUE, call.value, label)
    }

    /** JSON escapes line breaks and the other control characters below a space; these it leaves as they are. */
    private fun unseen(c: Char) = c.isISOControl() || c == '\u2028' || c == '\u2029'

    /** Where calls to [connector] go and as whom: another address, sign-in or command is another server. */
    private fun serverOf(connector: Connector): String {
        val target = listOf(connector.baseUrl, connector.auth.toString(), connector.local.toString(), connector.template).joinToString("\n")
        return MessageDigest.getInstance("SHA-256").digest(target.encodeToByteArray()).joinToString("") { "%02x".format(it) }
    }

    const val CALL = "mcp_call"
}
