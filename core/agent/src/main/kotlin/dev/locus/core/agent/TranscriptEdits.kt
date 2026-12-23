package dev.locus.core.agent

import dev.locus.core.model.ConnectedFolders
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.Message
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPairs
import dev.locus.core.model.startsTurn
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The file tool calls of a transcript that succeeded, as [CodeChange]s, for a turn Locus has no tracked change of:
 * the completion check before anything is tracked, and a receipt whose turn's rows were pruned. Each carries its
 * reply and its turn (the first message after the latest one that starts a turn, as change tracking keys turns).
 */
internal object TranscriptEdits {
    private const val DELETE = "delete_path"

    /** Calls that may create the file they name: a first one of these with a last [DELETE] is no change. */
    private val CREATES = setOf("write_file", "copy_path")

    /** [messages]' successful file tool calls; paths in [projectFolder] in a project chat, a connected folder's as it is. */
    fun of(messages: List<Message>, projectFolder: String?): List<CodeChange> {
        val results = ToolPairs.results(messages)
        val out = ArrayList<CodeChange>()
        var turn = ""
        var fresh = true
        messages.forEach { m ->
            if (m.startsTurn()) {
                fresh = true
                return@forEach
            }
            if (fresh) turn = m.id
            fresh = false
            if (m.role != Role.ASSISTANT) return@forEach
            m.toolCalls.forEach { c ->
                val (name, args) = DiscoveryTools.unwrap(c.name, c.argumentsJson)
                val ok = results[ToolPairs.key(m.id, c.id)]?.isError == false
                if (ok && name in CompletionCheck.EDIT_TOOLS) {
                    out += CodeChange(path(name, args, projectFolder), m.createdAt, c.id, name, deleted = name == DELETE, messageId = m.id, turn = turn)
                }
            }
        }
        return withoutPassingFiles(out)
    }

    /** A file a turn wrote first and deleted last was made and removed within it: change tracking keeps no row for it. */
    private fun withoutPassingFiles(changes: List<CodeChange>): List<CodeChange> {
        val passing = changes.groupBy { it.turn to it.path }.filterValues { it.first().toolName in CREATES && it.last().toolName == DELETE }.keys
        return changes.filterNot { (it.turn to it.path) in passing }
    }

    /** The path a call changed (`path`, else `to`), as change tracking names it. */
    private fun path(name: String, args: String, projectFolder: String?): String {
        val raw = (arg(args, "path") ?: arg(args, "to"))?.removePrefix("./")?.trimStart('/')?.ifEmpty { null } ?: "a file ($name)"
        return if (projectFolder == null || raw.startsWith(ConnectedFolders.PREFIX + "/")) raw else "$projectFolder/$raw"
    }

    private fun arg(json: String, key: String): String? = runCatching {
        ((Json.parseToJsonElement(json) as? JsonObject)?.get(key) as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()
}
