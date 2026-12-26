package dev.locus.core.ui

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import dev.locus.core.agent.ApprovalAnswer
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.ApprovalScope
import dev.locus.core.designsystem.InlineCode
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.leftToRight
import dev.locus.core.model.ApprovalScopeKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * What the approval card's `Allow | ▾` offers and what it shows of a command (docs/design/remembered-approvals.md,
 * "Choices on the card"). Pure, so the choices are tested without drawing the card.
 */

/**
 * The menu under Allow, in order: allow in this chat and always (what [ApprovalRequest.remember] offers), then the
 * site for the rest of the task ([ApprovalRequest.siteForTask]). Empty, so Allow is a plain button, when nothing may
 * be remembered or the card can't be answered any more.
 */
internal fun allowChoices(request: ApprovalRequest, answerable: Boolean): List<ApprovalAnswer> {
    if (!answerable) return emptyList()
    return buildList {
        request.remember?.let { offer ->
            add(ApprovalAnswer.ALLOW_FOR_CHAT)
            if (offer.always) add(ApprovalAnswer.ALLOW_ALWAYS)
        }
        if (request.siteForTask != null) add(ApprovalAnswer.ALLOW_SITE_FOR_TASK)
    }
}

/** The call's `command` argument (run_command, ssh_exec and the like) as sent; null when there's none, it's blank, or the JSON doesn't parse. */
internal fun approvalCommand(argumentsJson: String): String? {
    val args = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
    val command = args?.get("command") as? JsonPrimitive
    return command?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }
}

/** [summaryWithoutCommand] with the command as the line has it: its direction characters shown, and isolated in a right-to-left language. */
internal fun summaryWithoutCommand(resources: Resources, summary: String, command: String): String =
    summaryWithoutCommand(summary, resources.leftToRight(directionShown(command))).takeIf { it != summary } ?: summaryWithoutCommand(summary, directionShown(command))

/**
 * [summary] without [command] where the tool's line ends with it ("Run: npm test" becomes "Run:"), since the card
 * shows the command on its own just under it; the lines after it (why it asks) stay. The command must be in the
 * first line and end it, as every language's command lines put it; anything else is returned as it is, so the card
 * may repeat a command but never loses words.
 */
internal fun summaryWithoutCommand(summary: String, command: String): String {
    val found = { from: Int -> summary.indexOf(command, from).takeIf { it >= 0 } }
    // The whole command: it starts the line or follows a space or a colon, and ends the line.
    val starts = { at: Int -> at == 0 || summary[at - 1].isWhitespace() || summary[at - 1] == ':' || summary[at - 1] == '：' }
    val at = generateSequence(found(0).takeIf { command.isNotEmpty() }) { found(it + 1) }
        .takeWhile { '\n' !in summary.substring(0, it) }
        .firstOrNull { val end = it + command.length; starts(it) && (end == summary.length || summary[end] == '\n') }
        ?: return summary
    val head = summary.substring(0, at).trimEnd()
    val rest = summary.substring(at + command.length)
    return if (head.isEmpty()) rest.trimStart('\n') else head + rest
}

/** A menu item's words: "Allow `npm test …` in this chat", "Always allow `npm test …`", "Allow api.example.com for the rest of this task". */
@Composable
internal fun allowChoiceLabel(choice: ApprovalAnswer, request: ApprovalRequest): AnnotatedString {
    val scope = request.remember?.scope
    return when {
        choice == ApprovalAnswer.ALLOW_FOR_CHAT && scope != null -> scopeText(R.string.ui_approval_allow_in_chat, scope)
        choice == ApprovalAnswer.ALLOW_ALWAYS && scope != null -> scopeText(R.string.ui_approval_always_allow, scope)
        choice == ApprovalAnswer.ALLOW_SITE_FOR_TASK -> AnnotatedString(stringResource(R.string.ui_approval_site_for_task, LocalResources.current.leftToRight(directionShown(request.siteForTask.orEmpty()))))
        else -> AnnotatedString(stringResource(R.string.ui_approval_allow))
    }
}

/** [res] with the scope as its one argument, a command in the code font as everywhere else it's named. */
@Composable
private fun scopeText(res: Int, scope: ApprovalScope): AnnotatedString {
    // One string with the scope as its argument, so a translation can move it; the marker shows where it landed.
    val text = stringResource(res, SCOPE_MARKER)
    val label = LocalResources.current.leftToRight(directionShown(scope.label))
    val at = text.indexOf(SCOPE_MARKER)
    return buildAnnotatedString {
        if (at < 0) {
            append(text)
            return@buildAnnotatedString
        }
        append(text.substring(0, at))
        if (scope.kind == ApprovalScopeKind.COMMAND) withStyle(InlineCode) { append(label) } else append(label)
        append(text.substring(at + SCOPE_MARKER.length))
    }
}

private const val SCOPE_MARKER = "\uFFFC"
