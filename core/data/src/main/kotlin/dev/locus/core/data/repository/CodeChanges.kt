package dev.locus.core.data.repository

import dev.locus.core.agent.CodeChange

/**
 * Tracked changes as the [CodeChange]s core/agent's `StaleChecks` reads: one per edit in a change's history, or one
 * for the whole row (its last time, call and tool) when no history was kept, as after a restored backup. Folders
 * aren't files a run reads, so they're left out.
 */
object CodeChanges {
    fun of(changes: List<TrackedChange>): List<CodeChange> = changes.filterNot { it.isDirectory }.flatMap(::of)

    /** [of], by the turn each change belongs to. */
    fun byTurn(changes: List<TrackedChange>): Map<String, List<CodeChange>> = changes.groupBy { it.turnId }.mapValues { of(it.value) }

    private fun of(c: TrackedChange): List<CodeChange> {
        val created = c.kind == TrackedChange.Kind.CREATED
        val deleted = c.kind == TrackedChange.Kind.DELETED
        if (c.edits.isEmpty()) {
            return listOf(CodeChange(c.path, c.updatedAt, c.callId, c.toolName, created, deleted, undoneAt = c.undoneAt, row = c.id, turn = c.turnId))
        }
        return c.edits.mapIndexed { i, e ->
            CodeChange(
                path = c.path, at = e.at, callId = e.callId, toolName = e.toolName,
                created = created && i == 0, deleted = deleted && i == c.edits.lastIndex,
                afterSha256 = e.afterSha256, undoneAt = c.undoneAt, row = c.id, turn = c.turnId,
            )
        }
    }
}
