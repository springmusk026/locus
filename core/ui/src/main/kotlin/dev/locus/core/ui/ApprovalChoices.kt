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
import dev.locus.core.designsystem.isolated
import dev.locus.core.designsystem.leftToRight
import dev.locus.core.model.ApprovalScopeKind
import dev.locus.core.model.ExactCall

/*
 * How long the approval card may allow something and what it shows of a command (docs/design/remembered-approvals.md,
 * "Choices on the card"). Pure, so the choices are tested without drawing the card.
 */

/**
 * The wider allows beside Once, in order: allow in this chat and always (what [ApprovalRequest.remember] offers), then the
 * site for the rest of the task ([ApprovalRequest.siteForTask]). Empty when nothing may be remembered or the
 * card can't be answered any more.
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

/** The card's choice, Once first; Once alone is none. */
internal fun answerChoices(request: ApprovalRequest): List<ApprovalAnswer> = listOf(ApprovalAnswer.ALLOW) + allowChoices(request, answerable = true)

/** A choice's name on its button. */
@Composable
internal fun allowName(choice: ApprovalAnswer): String = stringResource(
    when (choice) {
        ApprovalAnswer.ALLOW_FOR_CHAT -> R.string.ui_approval_this_chat
        ApprovalAnswer.ALLOW_ALWAYS -> R.string.ui_approval_always
        ApprovalAnswer.ALLOW_SITE_FOR_TASK -> R.string.ui_approval_this_task
        else -> R.string.ui_approval_once
    },
)

/** The line over the choice: what [chosen] allows. For Once, what the choice is about. */
@Composable
internal fun allowedLine(chosen: ApprovalAnswer, request: ApprovalRequest): AnnotatedString {
    val scope = request.remember?.scope
    return when {
        chosen != ApprovalAnswer.ALLOW -> allowChoiceLabel(chosen, request)
        scope != null -> scopeText(R.string.ui_approval_allow_scope, scope)
        else -> AnnotatedString(stringResource(R.string.ui_approval_allow_scope, LocalResources.current.leftToRight(directionShown(request.siteForTask.orEmpty()))))
    }
}

/** Where and how long "Always" counts: in the chats of the request's project, or those outside projects ([dev.locus.core.agent.ApprovalScopes.applicable]). */
@Composable
internal fun alwaysReach(request: ApprovalRequest): String {
    val place = request.place
    val project = place?.project
    return when {
        place == null -> stringResource(R.string.ui_approval_always_reach)
        project == null -> stringResource(R.string.ui_approval_always_reach_no_project)
        // Another name stands beside its label on the card, never in this sentence.
        !isPlainName(project) -> stringResource(R.string.ui_approval_always_reach_this_project)
        else -> stringResource(R.string.ui_approval_always_reach_project, LocalResources.current.isolated(project))
    }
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

/** A wider allow in full: "Allow `npm test …` in this chat", "Always allow `npm test …`", "Allow api.example.com for the rest of this task". */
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
    val call = if (scope.kind == ApprovalScopeKind.VALUE) ExactCall.read(scope.value) else null
    val label = call?.let { exactCallText(LocalResources.current, scope.label, it) } ?: LocalResources.current.leftToRight(directionShown(scope.label))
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

/** A connector call a rule covers, every value as it is sent: "GitHub · Create issue with exactly {"title":"Bug"}". */
fun exactCallText(resources: Resources, name: String, call: ExactCall): String {
    val shown = resources.isolated(directionShown(name))
    if (call.arguments.isEmpty()) return resources.getString(R.string.ui_approval_exact_call_empty, shown)
    return resources.getString(R.string.ui_approval_exact_call, shown, resources.leftToRight(directionShown(call.arguments.toString())))
}

private const val SCOPE_MARKER = "\uFFFC"
