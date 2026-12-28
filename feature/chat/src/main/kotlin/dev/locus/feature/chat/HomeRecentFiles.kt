package dev.locus.feature.chat

import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/**
 * Home's recent files: [read] (a walk of the workspace) as soon as the chats are there, then again only when a chat was
 * written in (when the agent writes files) or rewound or switched to another branch (Rewind puts files back), at most
 * once a [debounceMs]. A rename, a pin or a status change re-emits the chat list but doesn't walk the workspace again.
 * Empty until the first read, and what was read last when Home comes back, so the section doesn't leave and return; a
 * read that fails shows none.
 */
@OptIn(FlowPreview::class)
internal fun recentFilesOn(
    chats: Flow<List<Conversation>>,
    debounceMs: Long = 1_000,
    read: suspend () -> List<WorkspaceEntry>,
): Flow<List<WorkspaceEntry>> {
    var last = emptyList<WorkspaceEntry>()
    return flow {
        emit(last)
        var waited = false
        emitAll(
            chats
                // A write moves the chat's last activity; a rewind (which puts files back) moves only its shown branch.
                .map { list -> list.maxOfOrNull { it.updatedAt } to list.associate { it.id to it.activeLeafId } }
                .distinctUntilChanged()
                .debounce { if (waited) debounceMs else 0L.also { waited = true } }
                .map { runCatchingCancellable { read() }.getOrDefault(emptyList()).also { last = it } },
        )
    }
}
