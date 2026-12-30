package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.locus.core.designsystem.WorkingStatusLine
import kotlinx.coroutines.delay

/**
 * What an agent does right now, and for how long the run has gone on ([since]): "Running the tests · 1m 20s". The one
 * thing in a chat that moves (docs/design/chat-steps.md); while the agent waits for the user there is none. The time
 * starts after [SHOWN_AFTER_MS], and TalkBack hears only the words: the seconds would be a new text each second.
 */
@Composable
internal fun RunningLine(text: String, since: Long?, modifier: Modifier = Modifier, maxLines: Int = 1) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(since) {
        while (since != null) {
            now = System.currentTimeMillis()
            delay(SECOND_MS)
        }
    }
    val elapsed = since?.let { now - it }?.takeIf { it >= SHOWN_AFTER_MS }?.let { durationInWords(LocalResources.current, it) }
    WorkingStatusLine(
        listOfNotNull(text, elapsed?.let(::unbreakable)).joinToString(" · "),
        modifier.semantics(mergeDescendants = true) { contentDescription = text },
        maxLines = maxLines,
    )
}

private const val SECOND_MS = 1_000L
private const val SHOWN_AFTER_MS = 10_000L
