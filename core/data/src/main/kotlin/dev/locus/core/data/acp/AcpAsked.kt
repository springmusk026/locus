package dev.locus.core.data.acp

import androidx.annotation.StringRes
import dev.locus.core.agent.agentSaysCall
import dev.locus.core.agent.approvalCommand
import dev.locus.core.agent.argumentsOf
import dev.locus.core.agent.saysLines
import dev.locus.core.agent.saysWhole
import dev.locus.core.data.R
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The command a permission request is about, from what the agent sent with it; null when it isn't one. */
val AcpToolCall.command: String? get() = input?.let(::approvalCommand)

/** The input's own words for the call ("Run the tests"): the agent's comment, which changes nothing about what runs. */
val AcpToolCall.comment: String? get() = (fields["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The input's fields by name; empty when it isn't an object or was too long to keep whole. */
val AcpToolCall.fields: JsonObject get() = input?.let(::argumentsOf) ?: JsonObject(emptyMap())

/** Whether Locus kept only a part of what the agent sent: of the input ([AcpToolContent.MAX_TEXT]), or of a text or change beside it. */
val AcpToolCall.cut: Boolean get() = (input?.length ?: 0) >= AcpToolContent.MAX_TEXT || content.any { it is AcpToolContent.Text && it.cut }

/** Whether [text] is the command itself, as an agent writes it (in backticks, or plain). */
private fun AcpToolCall.isCommand(text: String): Boolean = command?.trim().let { it != null && text.trim().trim('`').trim() == it }

/** What a surface without the card says of the request: the agent's title and, where that isn't the command itself, the command on a line of its own. */
fun AcpToolCall.asked(): String = listOfNotNull(title.trim().ifEmpty { null }, command?.trim()?.takeUnless { isCommand(title) }).joinToString("\n")

/**
 * The texts the agent sent beside its title that [words] don't already hold line for line, and that aren't the command again.
 */
fun AcpToolCall.textsBeside(words: String): List<String> =
    content.filterIsInstance<AcpToolContent.Text>().map { it.text.trim() }.filterNot { it.isEmpty() || isCommand(it) || saysLines(words, it) }

/**
 * What the card has as the agent's words: its title and, for a command, its comment on it; null where they are the command again.
 */
val AcpToolCall.words: String?
    get() = listOfNotNull(title, comment.takeIf { command != null }).map { it.trim() }.distinct().filterNot { it.isEmpty() || isCommand(it) }.joinToString("\n").ifEmpty { null }

/**
 * Whether [asked] is all there is to read: no change to a file, no text, picture or place beyond it, and nothing in the
 * input it leaves out ([agentSaysCall]). Only then may a surface without the card offer to allow it.
 */
val AcpToolCall.saidInWords: Boolean
    get() {
        val comment = comment?.takeIf { command != null && it.isNotBlank() }
        val rest = if (input == null) JsonObject(emptyMap()) else argumentsOf(input)?.let { if (comment != null) JsonObject(it - "description") else it }
        // An input that isn't an object of fields can't be held against the words.
        return asked().isNotEmpty() && !cut && rest != null && nothingBeside(listOfNotNull(title, comment).joinToString("\n")) &&
            agentSaysCall(title, rest, command != null, looksOnly)
    }

/** Whether the call changes nothing, by its kind, which the request's title names ([ExternalPermission.title]). */
private val AcpToolCall.looksOnly: Boolean get() = kind == AcpToolKind.READ || kind == AcpToolKind.SEARCH || kind == AcpToolKind.FETCH

/** Whether [words] hold every text beside them, and the title every place; a change, a file or a terminal they can't. */
private fun AcpToolCall.nothingBeside(words: String): Boolean =
    content.all { it is AcpToolContent.Text } && textsBeside(words).isEmpty() && locations.all { it.line == null && if (looksOnly) saysWhole(title, it.path) else title.trim() == it.path }

/** What the agent wants to do, by the kind it gave the call: "Claude wants to delete a file" (%1$s is its name); "Claude asks" where the kind doesn't say. */
val ExternalPermission.title: Int
    @StringRes get() = if (fromLocus) R.string.data_agent_file_title else when (call.kind) {
        AcpToolKind.EXECUTE -> R.string.data_agent_wants_run
        AcpToolKind.EDIT -> R.string.data_agent_wants_edit
        AcpToolKind.DELETE -> R.string.data_agent_wants_delete
        AcpToolKind.MOVE -> R.string.data_agent_wants_move
        AcpToolKind.READ -> R.string.data_agent_wants_read
        AcpToolKind.SEARCH -> R.string.data_agent_wants_search
        AcpToolKind.FETCH -> R.string.data_agent_wants_fetch
        AcpToolKind.THINK, AcpToolKind.SWITCH_MODE, AcpToolKind.OTHER -> R.string.data_agent_asks
    }
