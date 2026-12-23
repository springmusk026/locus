package dev.locus.core.agent

import dev.locus.core.model.ConnectedFolders
import dev.locus.core.model.DiscoveryTools
import dev.locus.core.model.Message
import dev.locus.core.model.Part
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

    /** How `write_file` answers when the file was there before: then removing it is a change. */
    private const val REPLACED = "Replaced "

    /**
     * [messages]' successful file tool calls; paths in [projectFolder] in a project chat, a connected folder's as it is.
     * Give it the whole transcript, not a task's part: a task can start in the middle of a turn.
     */
    fun of(messages: List<Message>, projectFolder: String?): List<CodeChange> {
        val results = ToolPairs.results(messages)
        val turns = turns(messages)
        val made = HashSet<CodeChange>()
        val out = messages.filter { it.role == Role.ASSISTANT }.flatMap { m ->
            m.toolCalls.mapNotNull { c ->
                val (name, args) = DiscoveryTools.unwrap(c.name, c.argumentsJson)
                val result = results[ToolPairs.key(m.id, c.id)]?.takeIf { !it.isError && name in CompletionCheck.EDIT_TOOLS } ?: return@mapNotNull null
                CodeChange(path(name, args, projectFolder), m.createdAt, c.id, name, deleted = name == DELETE, messageId = m.id, turn = turns[m.id].orEmpty())
                    .also { if (name in CREATES && !result.content.startsWith(REPLACED)) made += it }
            }
        }
        // A file a turn first made and last deleted was never there after it: change tracking keeps no row for it.
        val passing = out.groupBy { it.turn to it.path }.filterValues { it.first() in made && it.last().toolName == DELETE }.keys
        return out.filterNot { (it.turn to it.path) in passing }
    }

    /**
     * Each message's turn, as change tracking names it ([dev.locus.core.agent.tools.ChangeOwner.turnId]): the first
     * message after the latest one that starts a turn. The run counts that in its own transcript, where a background
     * summary goes before the messages it kept ([Compaction.place]), not where it's stored.
     */
    fun turns(messages: List<Message>): Map<String, String> {
        val out = HashMap<String, String>()
        var turn: String? = null
        messages.forEachIndexed { i, m ->
            if (m.startsTurn()) {
                val kept = keptBy(m, messages, i)
                // A message that starts a turn among the kept ones still does, so its turn goes on.
                if (kept.none { it.startsTurn() }) turn = kept.firstOrNull()?.id
            } else {
                out[m.id] = turn ?: m.id.also { turn = it }
            }
        }
        return out
    }

    /** The messages a background summary stored at [at] left in place: those after the last one it covers. */
    private fun keptBy(m: Message, messages: List<Message>, at: Int): List<Message> {
        val covers = m.parts.filterIsInstance<Part.Checkpoint>().lastOrNull()?.coversUpTo ?: return emptyList()
        val last = messages.indexOfFirst { it.id == covers }
        return if (last in 0 until at) messages.subList(last + 1, at) else emptyList()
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
