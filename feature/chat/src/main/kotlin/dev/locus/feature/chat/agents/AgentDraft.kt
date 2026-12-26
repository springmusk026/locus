package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.data.repository.addedToDraft
import dev.locus.core.data.repository.joinedDraft

/**
 * The chat's draft beside the box: [saved], as it stood when the screen opened, and words [returned] to the box while it's
 * open (a reply from the chat's notification that wasn't sent); [onReturned] once they're in.
 */
internal class AgentDraft(val saved: String? = null, val returned: String? = null, val onReturned: (String) -> Unit = {})

/**
 * Puts what was added to the draft after what the box holds, or after the text set aside while a queued message is edited
 * ([QueueEdit.draft]). Gives what sets the box's text ([setBox]), which saves the draft ([onDraftChange]) with it.
 */
@Composable
internal fun rememberDraftBox(draft: AgentDraft, edit: QueueEdit, text: String, onDraftChange: (String) -> Unit, setBox: (String) -> Unit): (String) -> Unit {
    val setText = { t: String -> setBox(t); onDraftChange(edit.draft(t)) }
    val add = { words: String ->
        val whole = joinedDraft(edit.draft(text), words)
        if (edit.editing == null) {
            setText(whole)
        } else {
            edit.stashed = whole
            onDraftChange(whole)
        }
    }
    LaunchedEffect(Unit) {
        // Added while this screen was closed: the box Android restored doesn't have it.
        if (draft.returned == null) draft.saved?.let { addedToDraft(edit.draft(text), it) }?.let(add)
    }
    LaunchedEffect(draft.returned) {
        draft.returned?.let { words ->
            add(words)
            draft.onReturned(words)
        }
    }
    return setText
}

@Composable
internal fun rememberAgentDraft(viewModel: ExternalChatViewModel): AgentDraft {
    val saved = remember(viewModel) { viewModel.savedDraft }
    val returned by viewModel.returned.collectAsStateWithLifecycle()
    return AgentDraft(saved, returned, viewModel::returnedDone)
}
