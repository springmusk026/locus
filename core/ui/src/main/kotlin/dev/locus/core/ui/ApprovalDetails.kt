package dev.locus.core.ui

import android.content.res.Resources
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.argumentsOf
import dev.locus.core.designsystem.KeyValueRow
import dev.locus.core.designsystem.Spacing
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.isolated
import kotlinx.serialization.json.JsonPrimitive

/** Where a command of Locus's own would run: its [folder] as sent, null for the one it runs in anyway, the chat's [project] and the [machine]. */
internal data class CommandPlace(val folder: String?, val project: String?, val machine: String?)

/** [request]'s place, for a command of Locus's own whose place is known and whose folder can be told in words; else null, and the folder has its row. */
internal fun commandPlace(request: ApprovalRequest): CommandPlace? {
    val place = request.place?.takeIf { request.toolName == RUN_COMMAND } ?: return null
    val sent = argumentsOf(request.argumentsJson)?.get(FOLDER)
    if (sent != null && !(sent is JsonPrimitive && sent.isString)) return null
    val folder = (sent as? JsonPrimitive)?.content
    return if (folder == "") null else CommandPlace(folder?.takeUnless { it in OWN_FOLDER }, place.project, place.machine)
}

/** "In garden-app, on this phone", under the command. */
internal fun placeLine(resources: Resources, request: ApprovalRequest): String? {
    val place = commandPlace(request) ?: return null
    val name = (place.folder ?: place.project)?.let { resources.isolated(directionShown(it)) }
    val machine = place.machine?.let { resources.isolated(directionShown(it)) }
    return when {
        machine != null -> resources.getString(R.string.ui_approval_place_machine, name ?: resources.getString(R.string.ui_approval_workspace), machine)
        name != null -> resources.getString(R.string.ui_approval_place_phone, name)
        else -> resources.getString(R.string.ui_approval_place_workspace)
    }
}

/** The rows without the folder, where [placeLine] says it. */
internal fun ApprovalPreview.withoutFolder(): ApprovalPreview = copy(rest = rest.filterNot { it.label == FOLDER })

/** Whether the card's words leave any argument of [request] to be shown as the tool gave it: all but a command and the place it runs in. */
internal fun argumentsLeft(request: ApprovalRequest): Boolean {
    val names = argumentsOf(request.argumentsJson)?.keys ?: return true
    return (names - if (commandPlace(request) != null) setOf(COMMAND, FOLDER) else emptySet()).isNotEmpty()
}

/**
 * The card's Details: where it runs, why it asks where Locus knows it and the card hasn't said it, why it can't be
 * remembered, then every argument the words don't cover as the tool gave it, with the tool's name.
 */
@Composable
internal fun ApprovalDetails(request: ApprovalRequest, modifier: Modifier = Modifier) = Column(modifier.fillMaxWidth()) {
    val resources = LocalResources.current
    val place = remember(request) { commandPlace(request) }
    if (place != null) {
        Fact(R.string.ui_approval_fact_where, place.machine ?: stringResource(R.string.ui_approval_fact_phone))
        Fact(R.string.ui_approval_fact_folder, place.folder ?: place.project ?: stringResource(R.string.ui_approval_workspace))
    }
    // A plain Ask: nothing else made it ask. What did (outside content, a rule, the reviewer) stands on the card itself.
    val plain = request.flags?.isEmpty() == true && request.reviewerNote == null && remember(request, resources) { approvalSays(resources, request).reasons.isEmpty() }
    if (plain) Fact(R.string.ui_approval_fact_why, stringResource(R.string.ui_approval_fact_why_set))
    request.rememberNote?.takeIf { request.remember == null }?.let { Fact(R.string.ui_approval_fact_once, it) }
    if (argumentsLeft(request)) {
        Column(Modifier.padding(top = Spacing.xs)) { ApprovalArguments(request) }
    } else {
        Fact(R.string.ui_approval_fact_tool, request.toolName)
    }
}

@Composable
private fun Fact(label: Int, value: String) = KeyValueRow(stringResource(label), directionShown(value), dense = true, valueMaxLines = Int.MAX_VALUE)

private const val RUN_COMMAND = "run_command"
private const val COMMAND = "command"
private const val FOLDER = "cwd"

/** The folder a command runs in when nobody says one. */
private val OWN_FOLDER = setOf(".", "/workspace", "/workspace/")
