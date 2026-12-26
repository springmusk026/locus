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

/** Puts what was added to the draft after what the box holds, or after the text set aside while a queued message is edited. */
@Composable
internal fun DraftEffects(draft: AgentDraft, edit: QueueEdit, text: String, setText: (String) -> Unit) {
    val add = { words: String -> if (edit.editing != null) edit.stashed = joinedDraft(edit.stashed, words) else setText(joinedDraft(text, words)) }
    LaunchedEffect(Unit) {
        // Added while this screen was closed: the box Android restored doesn't have it.
        if (draft.returned == null) draft.saved?.let { addedToDraft(text, it) }?.let(add)
    }
    LaunchedEffect(draft.returned) {
        draft.returned?.let { words ->
            add(words)
            draft.onReturned(words)
        }
    }
}

@Composable
internal fun rememberAgentDraft(viewModel: ExternalChatViewModel): AgentDraft {
    val saved = remember(viewModel) { viewModel.savedDraft }
    val returned by viewModel.returned.collectAsStateWithLifecycle()
    return AgentDraft(saved, returned, viewModel::returnedDone)
}
