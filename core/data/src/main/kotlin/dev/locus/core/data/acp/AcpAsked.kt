package dev.locus.core.data.acp

import dev.locus.core.agent.approvalCommand
import dev.locus.core.agent.argumentsOf
import dev.locus.core.agent.saysCall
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

/** What a surface without the card says of the request: the agent's title and, where that isn't the command itself, the command. */
fun AcpToolCall.asked(): String {
    val command = command?.trim()?.takeIf { it !in title }
    return listOfNotNull(title.trim().ifEmpty { null }, command).joinToString("\n")
}

/**
 * Whether [asked] is all there is to read: no change to a file, no text, picture or place beyond it, and nothing in the
 * input it leaves out ([saysCall]). Only then may a surface without the card offer to allow it.
 */
val AcpToolCall.saidInWords: Boolean
    get() {
        val asked = asked()
        val comment = comment?.takeIf { command != null }
        val texts = content.all { it is AcpToolContent.Text && (it.text.trim() in asked || it.text.trim() == comment?.trim()) }
        val places = locations.all { it.line == null && it.path in asked }
        // An input that isn't an object of fields can't be held against the words.
        val args = if (input == null) JsonObject(emptyMap()) else argumentsOf(input)
        val rest = if (comment != null) args?.let { JsonObject(it - "description") } else args
        return asked.isNotEmpty() && !cut && texts && places && rest != null && saysCall(asked, rest, passedOn = true)
    }
