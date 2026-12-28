package dev.locus.core.data.backup

import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.FoundTool
import dev.locus.core.model.Part
import dev.locus.core.model.ToolExtra
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * A message's parts (`messages.partsJson`) as a backup without keys keeps them (#847): decoded with the app's own Json,
 * every text of every part cleaned (a text, a call's arguments, a result and what only the user sees with it, an
 * attachment's name, a checkpoint's summary, messages and checklist, the reasoning shown, a found tool's description and
 * schema texts), and encoded again. Ids, call ids, tool names, paths, formats and kinds stay. A row nothing changes in
 * stays byte for byte; one that doesn't decode is cleaned as JSON or text ([BackupText.text]).
 */
internal object BackupParts {
    private val json = ConversationRepository.json
    private val serializer = ConversationRepository.partsSerializer

    /** Schema keys whose values are text a person wrote: everything else in a schema is its structure. */
    private val SCHEMA_TEXT = setOf("description", "title", "examples", "default")

    fun clean(partsJson: String, t: BackupText): String {
        val parts = if (t.mayHold(partsJson)) runCatching { json.decodeFromString(serializer, partsJson) }.getOrNull() else emptyList()
        // A found tool's schema nested deeper than JsonScan allows isn't walked (nothing else in parts nests).
        val deep = parts != null && JsonScan.tooDeep(partsJson)
        val cleaned = parts?.map { if (deep && it is Part.FoundTools) it else part(it, t) }
        return when {
            parts == null -> t.text(partsJson)
            cleaned == parts -> partsJson
            else -> json.encodeToString(serializer, cleaned!!)
        }
    }

    /**
     * Whether what the model sees of a message changed between [before] and [after] (its parts as `Message.forModel`
     * sends them, and without a result's extras, which no adapter sends). A change in the reasoning shown or in an extra
     * alone doesn't count. Parts that don't decode count as changed.
     */
    fun seenChanged(before: String, after: String): Boolean {
        fun seen(json: String) = runCatching { json.let { j -> this.json.decodeFromString(serializer, j) } }.getOrNull()
            ?.filterNot { it is Part.Reasoning }?.map { if (it is Part.ToolResult) it.copy(extras = emptyList()) else if (it is Part.ReplyPictures) Part.ReplyPictures(emptyList()) else it }
        val a = seen(before)
        return a == null || a != seen(after)
    }

    private fun part(p: Part, t: BackupText): Part = when (p) {
        is Part.Text -> p.copy(text = t.text(p.text))
        is Part.ToolCall -> p.copy(argumentsJson = t.arguments(p.argumentsJson))
        is Part.Attachment -> attachment(p, t)
        is Part.ToolResult -> p.copy(content = t.text(p.content), images = p.images.map { attachment(it, t) }, extras = p.extras.map { extra(it, t) })
        is Part.Checkpoint -> p.copy(summary = t.text(p.summary), recentUserMessages = p.recentUserMessages.map(t::text), todos = p.todos?.let(t::text))
        is Part.ReplyPictures -> p.copy(pictures = p.pictures.map { extra(it, t) })
        is Part.Reasoning -> p.copy(content = t.text(p.content))
        is Part.FoundTools -> p.copy(tools = p.tools.map { tool(it, t) })
        is Part.TurnEffort, Part.SystemInInput, Part.StrictContent, is Part.ThinkingDropped, is Part.TurnThinking -> p
    }

    private fun attachment(a: Part.Attachment, t: BackupText) = a.copy(name = t.text(a.name))

    private fun extra(e: ToolExtra, t: BackupText): ToolExtra = when (e) {
        is ToolExtra.Picture -> e.copy(image = attachment(e.image, t))
        is ToolExtra.File -> e.copy(name = t.text(e.name))
        // An address: a password in it and secret query values go, as on the Activity screen; ids in its path stay.
        is ToolExtra.Link -> e.copy(url = t.scrub(e.url), label = t.text(e.label))
        else -> e
    }

    private fun tool(tool: FoundTool, t: BackupText): FoundTool =
        if (!t.mayHold(tool.description) && !t.mayHold(tool.inputSchema.toString())) tool
        else tool.copy(description = t.text(tool.description), inputSchema = schema(tool.inputSchema, t) as JsonObject)

    /** A JSON Schema with only its descriptions, titles, examples and defaults cleaned: names, types and enums stay. */
    private fun schema(e: JsonElement, t: BackupText): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { (k, v) -> if (k in SCHEMA_TEXT) BackupJson.free(v, t, 0) else schema(v, t) })
        is JsonArray -> JsonArray(e.map { schema(it, t) })
        else -> e
    }
}
