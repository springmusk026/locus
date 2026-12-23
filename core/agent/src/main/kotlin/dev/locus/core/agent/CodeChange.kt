package dev.locus.core.agent

/**
 * One change to a file, as [StaleChecks] reads it: built from a tracked change's edit history (core/data
 * `CodeChanges`), or from a file tool's call in the transcript when nothing was tracked. Neutral on purpose, so the
 * rule that says a test run is out of date stays pure and is tested from fixtures.
 */
data class CodeChange(
    /** Relative to the whole workspace (`projects/app/src/a.kt` in a project chat), as tracked changes name it. */
    val path: String,
    /** When it was made: what a change by someone other than the chat's own calls is ordered by. */
    val at: Long,
    /** The call that made it; empty when nobody's call did (a change found between two edits, the user's). */
    val callId: String = "",
    /** "edit_file", "run_command"…; "command" for a change found between two edits. */
    val toolName: String = "",
    /** The file wasn't there before this change. */
    val created: Boolean = false,
    /** This change removed the file. */
    val deleted: Boolean = false,
    /** SHA-256 of the file after this change, when it was kept: an edit put back reads as no change. */
    val afterSha256: String? = null,
    /** When the user undid the tracked change this belongs to; null while it stands. */
    val undoneAt: Long? = null,
    /** The tracked change (one file in one turn) this belongs to, so its edits are undone together. */
    val row: Long? = null,
)
