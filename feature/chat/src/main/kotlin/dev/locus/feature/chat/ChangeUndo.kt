package dev.locus.feature.chat

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalResources
import dev.locus.core.data.agent.UndoNote
import dev.locus.core.data.repository.ChangeRepository
import dev.locus.core.data.repository.UndoBlock
import dev.locus.core.data.repository.UndoOutcome
import dev.locus.core.designsystem.LocusFeedback
import dev.locus.core.designsystem.Tone
import dev.locus.core.designsystem.UiText
import dev.locus.core.designsystem.joinSentences
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext

/**
 * Undo from a changes card, the same in a Locus chat and a coding agent's (docs/design/change-tracking.md): undoes,
 * tells the agent which files went back or didn't go back whole, and keeps what couldn't be undone for the screen to say
 * ([problems]). Both outlive the screen, so leaving the chat meanwhile loses neither.
 */
internal class ChangeUndo(private val changes: ChangeRepository, private val conversationId: String, private val tellAgent: (UndoNote) -> Unit) {
    /** Kept until the screen reads it, so a problem while it was away (a rotation, another screen) is still said. */
    private val reports = changes.undoReports.of(conversationId)

    /** Undos that didn't put everything back; one with no paths at all didn't run. */
    val problems: Flow<UndoOutcome> = reports.receiveAsFlow()

    /** Undoes changes [ids], or with [turnId] all of that turn's. Leaving the chat meanwhile doesn't stop it halfway. */
    suspend fun run(ids: List<Long>, turnId: String?) = withContext(NonCancellable) {
        val outcome = runCatching { if (turnId != null) changes.undoTurn(conversationId, turnId) else changes.undo(ids) }
        val done = outcome.getOrDefault(UndoOutcome())
        tellAgent(UndoNote(done.restored, done.incomplete))
        if (outcome.isFailure || !done.whole) reports.trySend(done)
    }
}

/** "2 files put back. 1 change couldn't be undone and still stands." */
internal fun undoProblemText(resources: Resources, outcome: UndoOutcome): String {
    if (outcome.whole) return resources.getString(R.string.chat_changes_undo_failed)
    return resources.joinSentences(
        listOfNotNull(
            outcome.restored.size.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_run_rewound_restored, it, it) },
            outcome.failed.size.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_changes_undo_left, it, it) },
            outcome.incomplete.size.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.chat_changes_undo_incomplete, it, it) },
        ),
    )
}

/** Says each of [problems] in the chat's own message host. */
@Composable
internal fun UndoProblems(problems: Flow<UndoOutcome>, host: LocusFeedback) {
    val feedback by rememberUpdatedState(host)
    val resources by rememberUpdatedState(LocalResources.current)
    LaunchedEffect(problems) {
        problems.collect { feedback.show(undoProblemText(resources, it), Tone.Critical) }
    }
}

/** Why a change can't be undone, for the confirm sheet; [folder] is the connected folder it was in, when that's the reason. */
internal fun undoBlockText(block: UndoBlock, folder: String?): UiText = when (block) {
    UndoBlock.NOT_TRACKED -> UiText.Res(R.string.chat_changes_cannot_undo_untracked)
    UndoBlock.NOTHING_LEFT -> UiText.Res(R.string.chat_changes_cannot_undo_nothing_left)
    UndoBlock.TRASH_GONE -> UiText.Res(R.string.chat_changes_cannot_undo)
    UndoBlock.SNAPSHOT_GONE -> UiText.Res(R.string.chat_changes_cannot_undo_snapshot)
    UndoBlock.UNREADABLE -> UiText.Res(R.string.chat_changes_cannot_undo_unreadable)
    UndoBlock.FOLDER_GONE -> UiText.Res(R.string.chat_changes_cannot_undo_folder_gone, folder.orEmpty())
    UndoBlock.FOLDER_TAKEN -> UiText.Res(R.string.chat_changes_cannot_undo_folder_taken, folder.orEmpty())
}
