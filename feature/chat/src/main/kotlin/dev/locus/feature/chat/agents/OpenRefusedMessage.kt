package dev.locus.feature.chat.agents

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.locus.core.designsystem.Locus
import dev.locus.core.designsystem.Tone
import dev.locus.feature.chat.R
import kotlinx.coroutines.flow.StateFlow

/**
 * Says once that a chat couldn't be opened because its agent or machine is no longer set up ([AgentsViewModel.refused],
 * [ExternalChatViewModel.refused]); [onDismiss] clears it once it's shown.
 */
@Composable
internal fun OpenRefusedMessage(refused: StateFlow<Boolean>, onDismiss: () -> Unit) {
    val now by refused.collectAsStateWithLifecycle()
    val dismiss by rememberUpdatedState(onDismiss)
    val feedback = Locus.feedback
    val text = stringResource(R.string.agents_open_refused)
    LaunchedEffect(now) {
        if (now) {
            feedback.show(text, Tone.Critical)
            dismiss()
        }
    }
}
