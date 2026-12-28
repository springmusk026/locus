package dev.locus.core.data.acp

import dev.locus.core.agent.approvalCommand
import dev.locus.core.agent.saysAll
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The command a permission request is about, from what the agent sent with it; null when it isn't one. */
val AcpToolCall.command: String? get() = input?.let(::approvalCommand)

/** The input's own words for the call ("Run the tests"): the agent's comment, which changes nothing about what runs. */
private val AcpToolCall.comment: String? get() = (fields["description"] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** The input's fields by name; empty when it isn't an object or was too long to keep whole. */
val AcpToolCall.fields: Map<String, kotlinx.serialization.json.JsonElement>
    get() = input?.let { runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull() }.orEmpty()

/** Whether Locus kept only the start of what the agent sent ([AcpToolContent.MAX_TEXT]). */
val AcpToolCall.inputCut: Boolean get() = (input?.length ?: 0) >= AcpToolContent.MAX_TEXT

/** What a surface without the card says of the request: the agent's title and, where that isn't the command itself, the command. */
fun AcpToolCall.asked(): String {
    val command = command?.trim()?.takeIf { it !in title }
    return listOfNotNull(title.trim().ifEmpty { null }, command).joinToString("\n")
}

/**
 * Whether [asked] is all there is to read: no change to a file, no text or picture beyond it, and nothing in the input it
 * leaves out. Only then may a surface without the card offer to allow it.
 */
val AcpToolCall.saidInWords: Boolean
    get() {
        val asked = asked()
        val comment = comment
        val known = comment?.takeIf { command != null }
        val rest = if (known != null) JsonObject(fields - "description").toString() else input.orEmpty()
        val content = content.all { it is AcpToolContent.Text && (it.text.isBlank() || it.text.trim() in asked || it.text.trim() == known?.trim()) }
        return asked.isNotEmpty() && !inputCut && content && saysAll(asked, rest)
    }
