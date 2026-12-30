package dev.locus.core.ui

import android.content.res.Resources
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.argumentsOf
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.isolated
import kotlinx.serialization.json.JsonPrimitive

/** Where a command of Locus's own would run: its [folder] as sent, null for the one it runs in anyway, the chat's [project] and the [machine]. */
internal data class CommandPlace(val folder: String?, val project: String?, val machine: String?)

/** [request]'s place, for a command of Locus's own whose place is known and whose folder can be told in words; else null, and the folder has its row. */
internal fun commandPlace(request: ApprovalRequest): CommandPlace? {
    val place = request.place?.takeIf { request.toolName == RUN_COMMAND } ?: return null
    val sent = argumentsOf(request.argumentsJson)?.get(FOLDER)
    val folder = (sent as? JsonPrimitive)?.takeIf { it.isString }?.content
    val told = sent == null || !folder.isNullOrEmpty()
    return if (told) CommandPlace(folder?.takeUnless { it in OWN_FOLDER }, place.project, place.machine) else null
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

private const val RUN_COMMAND = "run_command"
private const val COMMAND = "command"
private const val FOLDER = "cwd"

/** The folder a command runs in when nobody says one. */
private val OWN_FOLDER = setOf(".", "/workspace", "/workspace/")
