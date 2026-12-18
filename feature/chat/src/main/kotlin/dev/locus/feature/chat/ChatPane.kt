package dev.locus.feature.chat

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.locus.core.designsystem.EmptyState
import dev.locus.core.designsystem.LocusIcons

/** The chat pane beside home's list at expanded width before a chat is open (docs/design/adaptive-layout.md). */
@Composable
fun NoChatOpen(modifier: Modifier = Modifier) {
    // A surface of its own, so the title takes the theme's text colour as a screen's does.
    Surface(modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        EmptyState(stringResource(R.string.chat_pane_empty_title), stringResource(R.string.chat_pane_empty_body), icon = LocusIcons.Chats)
    }
}
