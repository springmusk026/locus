package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/**
 * Runs [act] when this chat, already open, is asked for a message again: [ask] went up since, also while the chat was
 * under other screens. Not on arrival: a chat opening at a message starts there.
 */
@Composable
internal fun OnFocusAsked(ask: Int, act: () -> Unit) {
    var seen by rememberSaveable { mutableIntStateOf(ask) }
    val run by rememberUpdatedState(act)
    LaunchedEffect(ask) {
        if (seen != ask) {
            seen = ask
            run()
        }
    }
}
