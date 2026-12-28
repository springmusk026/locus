package dev.locus.core.ui

import android.content.res.Resources
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.approvalCommand
import dev.locus.core.designsystem.approvalWords
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.isolated
import dev.locus.core.model.ApprovalPhrase

/**
 * What an approval says, part by part, each drawn as its own text (docs/design/approvals-waiting.md, "What the card
 * says"): [title] names the action, [body] is the rest of it, [command] the command it runs, [reasons] why it asks.
 * Between them they hold every word of [ApprovalRequest.summary].
 */
internal data class ApprovalSays(val title: String, val body: String, val command: String?, val reasons: List<String>)

internal fun approvalSays(resources: Resources, request: ApprovalRequest): ApprovalSays {
    val words = approvalWords(resources, request.summary, request.summaryText, request.reasonTexts, request.why)
    val command = approvalCommand(request.argumentsJson)
    // The command stands in its own block, so the line doesn't say it again ("Run:" above it).
    val action = command?.let { summaryWithoutCommand(resources, words.action, it) } ?: words.action
    val (title, body) = when {
        // Its rows say to whom, about what and the message whole; the line has only the message's start.
        request.toolName == EMAIL_SEND && !request.preview?.rows.isNullOrEmpty() -> resources.getString(R.string.ui_approval_title_email) to ""
        action != words.action -> commandTitle(resources, request, action)
        else -> plainTitle(resources, action)
    }
    return ApprovalSays(title, body, command, words.reasons)
}

/** The texts [request]'s card shows as the call has them, to look for characters that can't be seen. A file's change counts its own. */
internal fun shownTexts(request: ApprovalRequest): List<String> = listOfNotNull(request.summary, approvalCommand(request.argumentsJson)) +
    request.preview?.allRows.orEmpty().flatMap { listOf(it.label, it.value) } + listOfNotNull(request.preview?.memory?.content, request.preview?.memory?.summary)

/** "Run this command?", naming the computer it runs on; another line that ends in a command is the title itself. */
private fun commandTitle(resources: Resources, request: ApprovalRequest, action: String): Pair<String, String> {
    val run = resources.getString(R.string.ui_approval_title_command)
    val host = request.summaryText?.args?.firstOrNull() as? String
    return when (request.summaryText?.phrase) {
        ApprovalPhrase.RUN_COMMAND -> run to ""
        ApprovalPhrase.SSH_RUN -> resources.getString(R.string.ui_approval_title_command_on, resources.isolated(directionShown(host.orEmpty()))) to ""
        // Stored without its words as data: the English line under the title, unless it only says "Run".
        null -> run to action.withoutColon().takeIf { it != "Run" }.orEmpty()
        else -> plainTitle(resources, action.withoutColon())
    }
}

/** [action]'s first line as the title; one too long to read as a title goes under "Allow this?" with the rest, whole. */
private fun plainTitle(resources: Resources, action: String): Pair<String, String> {
    val first = action.lineSequence().first().trim()
    if (first.isEmpty() || first.length > TITLE_CHARS) return resources.getString(R.string.ui_approval_title) to action.trim()
    return first to action.substringAfter('\n', "").trim()
}

private fun String.withoutColon(): String = trimEnd().trimEnd(':', '：').trimEnd()

private const val EMAIL_SEND = "email_send"
private const val TITLE_CHARS = 120
