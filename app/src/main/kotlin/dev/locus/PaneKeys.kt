package dev.locus

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import dev.locus.feature.chat.isSearchShortcut

/**
 * A hardware keyboard while home and a chat are side by side (docs/design/adaptive-layout.md, "Keyboard"). The two
 * panes are one window: Ctrl+K searches home's chats from either of them, and Esc never falls through to Android's
 * back, which would leave the app from there. Esc while a turn runs is still the chat's stop: the chat takes it first.
 */
@Stable
internal class PaneKeys {
    /** Two-pane scenes on screen now ([ListDetailScene] counts itself in and out). */
    var shown by mutableIntStateOf(0)

    /** Ctrl+K presses in the two panes: home opens its search on each new value (its `searchKey`). */
    var search by mutableIntStateOf(0)
        private set

    /** Ctrl+K anywhere in the panes, while something in them has focus, before the pane with focus sees it. */
    fun Modifier.searchKeys(): Modifier = onPreviewKeyEvent { e -> e.isSearchShortcut().also { if (it) search++ } }

    /**
     * A key nothing in the window took (or pressed with nothing focused), as MainActivity's onKeyDown gets it.
     * True: taken. Only while the two panes show; elsewhere Esc is back, as it always was.
     */
    fun unhandled(event: android.view.KeyEvent): Boolean = when {
        shown == 0 -> false
        event.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE -> true
        KeyEvent(event).isSearchShortcut() -> true.also { search++ }
        else -> false
    }
}
