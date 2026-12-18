package dev.locus.feature.chat

import dev.locus.core.data.repository.WorkspaceEntry
import dev.locus.core.model.Conversation
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Home's recent files: [read] (a walk of the workspace) again only when a chat was written in (when the agent writes
 * files) or rewound or switched to another branch (Rewind puts files back), at most once a [debounceMs]. A rename,
 * a pin or a status change re-emits the chat list but doesn't walk the workspace again. Empty until the first read; a read that fails shows none.
 */
@OptIn(FlowPreview::class)
internal fun recentFilesOn(
    chats: Flow<List<Conversation>>,
    debounceMs: Long = 1_000,
    read: suspend () -> List<WorkspaceEntry>,
): Flow<List<WorkspaceEntry>> = chats
    // A write moves the chat's last activity; a rewind (which puts files back) moves only its shown branch.
    .map { list -> list.maxOfOrNull { it.updatedAt } to list.associate { it.id to it.activeLeafId } }
    .distinctUntilChanged()
    .debounce(debounceMs)
    .map { runCatching { read() }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }.getOrDefault(emptyList()) }
    .onStart { emit(emptyList()) }
