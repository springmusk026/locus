package dev.locus.core.data.attention

import dev.locus.core.data.acp.asked
import dev.locus.core.data.acp.saidInWords
import dev.locus.core.agent.ApprovalOrigin
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.model.ToolRisk

/**
 * A coding agent's permission request offered on Telegram (docs/design/telegram-remote.md, docs/design/needs-you.md):
 * the same Allow (once) and Deny as its notification. Telegram's desk keys requests by call id, so the chat and the
 * request's id are put in it ([agentCallId]), and [agentCall] reads them back for the answer.
 */
object AgentTelegram {
    private const val PREFIX = "agent:"

    /** The call id a permission request [id] in chat [chatId] is offered under; Locus's own call ids never start with it. */
    fun agentCallId(chatId: String, id: Long): String = "$PREFIX$id:$chatId"

    /** The chat and request id in [callId], or null when it is Locus's own call. */
    fun agentCall(callId: String): Pair<String, Long>? {
        val rest = callId.takeIf { it.startsWith(PREFIX) }?.removePrefix(PREFIX)
        val id = rest?.substringBefore(':')?.toLongOrNull()
        val chatId = rest?.substringAfter(':', "")?.takeIf { it.isNotEmpty() }
        return if (id == null || chatId == null) null else chatId to id
    }

    /**
     * [ask] as an approval Telegram can show. A request with no "allow once" option (only "always", which changes what
     * the agent may do from now on), or with more to read than its words, is shown without buttons: it has to be answered in Locus.
     */
    fun request(ask: Attention.AgentPermission): ApprovalRequest = ApprovalRequest(
        conversationId = ask.chatId,
        callId = agentCallId(ask.chatId, ask.permission.id),
        toolName = ask.permission.call.kind.name.lowercase(),
        risk = ToolRisk.EXECUTE,
        summary = ask.permission.call.asked(),
        argumentsJson = "{}",
        // One the reviewer flagged is allowed in Locus only, as Locus's own are.
        reviewerNote = ask.permission.note.takeIf { ask.permission.flagged },
        // Whether the words leave something out (a file's change, more of the input): Telegram shows no buttons then.
        lineSaysAll = ask.permission.call.saidInWords,
        origin = ApprovalOrigin(ask.agent, ask.agent),
        // Empty: a plain ask, with buttons. Null: Locus can't offer the answer here (no allow once), so no buttons.
        flags = if (ask.allowOnce != null && ask.rejectOnce != null) emptySet() else null,
    )

    /** Telegram's Allow or Deny for [ask]: the option it sends. */
    fun option(ask: Attention.AgentPermission, approve: Boolean): String? = if (approve) ask.allowOnce else ask.rejectOnce
}
