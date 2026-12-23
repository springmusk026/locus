package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay

/** Whether the chat ends on the user's message with nothing running and no other banner that says why. */
internal fun endsWithoutReply(state: ChatUiState): Boolean {
    val run = state.run
    val explained = run.interrupted || run.error != null || run.notice != null || run.queued.isNotEmpty()
    return !run.running && !explained && state.items.lastOrNull() is ChatItem.User
}

/**
 * [endsWithoutReply], once it has stayed so for [NO_REPLY_SETTLE_MS]. A run's end reaches the screen a few frames
 * before its saved reply is in the list; saying "no reply" in between would flash a card and make the chat jump.
 */
@Composable
internal fun rememberNoReply(state: ChatUiState): Boolean {
    val now = endsWithoutReply(state)
    var settled by remember { mutableStateOf(false) }
    LaunchedEffect(now) {
        if (now) delay(NO_REPLY_SETTLE_MS)
        settled = now
    }
    return now && settled
}

internal const val NO_REPLY_SETTLE_MS = 500L
