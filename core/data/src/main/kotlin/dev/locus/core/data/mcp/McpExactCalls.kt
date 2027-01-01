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

    /**
     * What sends, publishes, runs or pays. Locus's own tools for these ask every time (`email_send`, deploys, SSH), so a
     * connector's do too, whatever its hints say.
     */
    private val EVERY_TIME = setOf(
        "send", "email", "reply", "comment", "post", "publish", "tweet", "invite", "share", "grant", "deploy", "release", "merge", "approve",
        "push", "execute", "exec", "run", "invoke", "trigger", "eval", "pay", "charge", "refund", "transfer", "purchase", "buy", "order",
        "checkout", "subscribe", "donate", "sell", "trade", "withdraw", "sign",
    )

    /**
     * Whether a call of a tool named [name] with this [risk] may be remembered: one that reads, or one whose server says it
     * adds without deleting. Never one that may delete, gives no hint or isn't listed.
     */
    fun allowed(name: String, risk: McpToolRisk): Boolean = when (risk) {
        McpToolRisk.READ -> true
        McpToolRisk.ADDITIVE -> McpToolRisk.words(name).none { it in EVERY_TIME }
        else -> false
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
