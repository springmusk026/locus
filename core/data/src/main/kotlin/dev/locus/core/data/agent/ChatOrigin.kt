package dev.locus.core.data.agent

import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.Taint
import dev.locus.core.data.repository.ConversationRepository
import dev.locus.core.model.importedFrom

/**
 * What a file holds that is saved from chat [id] outside a run (an artifact, an export), for the workspace to remember
 * (docs/design/taint.md, "Files from outside"): what the chat had read, as for a file its agent writes. A coding agent's
 * chat is that agent's text, and an imported one was written outside Locus. Null when the chat had read nothing from outside.
 */
suspend fun ConversationRepository.originOf(id: String): FileOrigin? {
    val chat = get(id)
    return when {
        chat?.external == true -> FileOrigin.of(FileOrigin.Kind.AGENT)
        else -> FileOrigin.written(Taint.outsideFor(history(id)) + setOfNotNull("an imported chat".takeIf { chat?.importedFrom != null }))
    }
}
