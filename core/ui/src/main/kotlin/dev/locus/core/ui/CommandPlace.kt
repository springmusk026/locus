package dev.locus.core.ui

import android.content.res.Resources
import dev.locus.core.agent.ApprovalPreview
import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.CallMachine
import dev.locus.core.agent.CallPlace
import dev.locus.core.agent.argumentsOf
import dev.locus.core.designsystem.directionShown
import dev.locus.core.designsystem.isolated
import java.util.Locale
import kotlinx.serialization.json.JsonPrimitive

/** A label and its value. */
internal data class PlaceRow(val label: Int, val value: String)

/**
 * Where a command of Locus's own would run, as its card says it. The [sentence] is Locus's: only a plain name stands in it
 * ([isPlainName]). Every other name, and always the folder the agent chose, is a value with its label ([rows]); what the card
 * leaves out for its sentence is in Details ([more]). A machine that isn't known isn't named.
 */
internal data class CommandPlace(val sentence: String?, val rows: List<PlaceRow>, val more: List<PlaceRow>)

/** [request]'s place; null for any other call, and where its folder isn't one that can be shown as such, which then stays among the call's own rows. */
internal fun commandPlace(resources: Resources, request: ApprovalRequest): CommandPlace? {
    val sent = argumentsOf(request.argumentsJson)?.get(FOLDER)
    val folder = (sent as? JsonPrimitive)?.takeIf { it.isString }?.content
    val shows = request.toolName == RUN_COMMAND && (sent == null || !folder.isNullOrEmpty())
    return if (shows) commandPlace(resources, request.place, folder) else null
}

private fun commandPlace(resources: Resources, place: CallPlace?, folder: String?): CommandPlace {
    val machine = place?.machine
    val project = place?.project
    val sentence = machine?.let { placeSentence(resources, project, it) }
    val chosen = folder?.let { PlaceRow(R.string.ui_approval_fact_folder, shownInLine(it)) }
    val runsOn = machine?.let {
        PlaceRow(R.string.ui_approval_fact_where, if (it is CallMachine.Remote) shownInLine(it.name) else resources.getString(R.string.ui_approval_fact_phone))
    }
    val inProject = project?.let { PlaceRow(R.string.ui_approval_fact_project, shownInLine(it)) }
    return if (sentence != null) {
        // Its own folder is what the sentence says already.
        val rows = listOfNotNull(chosen.takeIf { folder !in OWN_FOLDER })
        CommandPlace(sentence, rows, listOfNotNull(runsOn, inProject))
    } else {
        CommandPlace(null, listOfNotNull(runsOn, inProject, chosen), emptyList())
    }
}

/** "In garden-app, on this phone", under the command. */
private fun placeSentence(resources: Resources, project: String?, machine: CallMachine): String? {
    val names = listOfNotNull(project, (machine as? CallMachine.Remote)?.name)
    if (!names.all(::isPlainName)) return null
    val name = project?.let(resources::isolated)
    return when {
        machine is CallMachine.Remote -> resources.getString(R.string.ui_approval_place_machine, name ?: resources.getString(R.string.ui_approval_workspace), resources.isolated(machine.name))
        name != null -> resources.getString(R.string.ui_approval_place_phone, name)
        else -> resources.getString(R.string.ui_approval_place_workspace)
    }
}

/** One short word of letters and digits, as Locus names a project's folder: it can't be read as more of the sentence it stands in. */
internal fun isPlainName(name: String): Boolean = name.length <= PLAIN_CHARS && PLAIN_NAME.matches(name) && directionShown(name) == name

/** [text] as a value on one line: characters that can't be seen are written out as everywhere, its line ends too. */
internal fun shownInLine(text: String): String =
    directionShown(text).replace(LINE_ENDS) { it.value.map { c -> String.format(Locale.ROOT, "[U+%04X]", c.code) }.joinToString("") }

/** The call's rows without the folder, which [CommandPlace] shows. */
internal fun ApprovalPreview.withoutFolder(): ApprovalPreview = copy(rest = rest.filterNot { it.label == FOLDER })

/** Whether the card's words leave any argument of [request] to be shown as the tool gave it: all but a command and the folder it runs in. */
internal fun argumentsLeft(request: ApprovalRequest, place: CommandPlace?): Boolean {
    val names = argumentsOf(request.argumentsJson)?.keys ?: return true
    return (names - if (place != null) setOf(COMMAND, FOLDER) else emptySet()).isNotEmpty()
}

private const val RUN_COMMAND = "run_command"
private const val COMMAND = "command"
private const val FOLDER = "cwd"

/** The folder a command runs in when nobody says one. */
private val OWN_FOLDER = setOf(null, ".", "/workspace", "/workspace/")

private const val PLAIN_CHARS = 40
private val PLAIN_NAME = Regex("[\\p{L}\\p{N}][\\p{L}\\p{N}._-]*")
private val LINE_ENDS = Regex("[\\r\\n\\t]+")
