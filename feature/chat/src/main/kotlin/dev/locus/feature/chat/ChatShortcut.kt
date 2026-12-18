package dev.locus.feature.chat

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type

/*
 * A hardware keyboard's shortcuts in the chats and on home (docs/design/adaptive-layout.md, "Keyboard").
 */

/** What a key press asks of a chat or home. */
internal enum class ChatShortcut {
    /** Ctrl+Enter: what the send button does. */
    Send,

    /** Esc: what the stop button does, while a turn runs. */
    Stop,

    /** Ctrl+K: home's chat search. */
    Search,
}

/**
 * The shortcut [key] is with these modifiers, or null. Plain Enter stays the box's (a new line in a chat). A key
 * held down ([repeat] above 0) is no shortcut, so holding Ctrl+Enter sends once. Pure.
 */
internal fun chatShortcutFor(
    key: Key,
    ctrl: Boolean,
    shift: Boolean = false,
    alt: Boolean = false,
    meta: Boolean = false,
    repeat: Int = 0,
): ChatShortcut? = when {
    repeat > 0 || shift || alt || meta -> null
    ctrl && (key == Key.Enter || key == Key.NumPadEnter) -> ChatShortcut.Send
    ctrl && key == Key.K -> ChatShortcut.Search
    !ctrl && key == Key.Escape -> ChatShortcut.Stop
    else -> null
}

/** This press's shortcut: on key down only, so one press acts once. */
internal fun KeyEvent.chatShortcut(): ChatShortcut? =
    if (type == KeyEventType.KeyDown) chatShortcutFor(key, isCtrlPressed, isShiftPressed, isAltPressed, isMetaPressed, nativeKeyEvent.repeatCount) else null

/** Ctrl+K pressed: home's search, wherever it was pressed (the app passes it on as home's `searchKey`). */
fun KeyEvent.isSearchShortcut(): Boolean = chatShortcut() == ChatShortcut.Search

/**
 * Ctrl+Enter in the composer sends when the send button would ([canSend]). It is taken either way, so it never
 * types a new line.
 */
internal fun Modifier.sendOnCtrlEnter(canSend: () -> Boolean, onSend: () -> Unit): Modifier = onPreviewKeyEvent { e ->
    val send = e.chatShortcut() == ChatShortcut.Send
    if (send && canSend()) onSend()
    send
}

/** Esc stops the turn while one [running]; otherwise it goes on (closing the keyboard, going back). */
internal fun Modifier.stopOnEscape(running: () -> Boolean, onStop: () -> Unit): Modifier = onPreviewKeyEvent { e ->
    val stop = e.chatShortcut() == ChatShortcut.Stop && running()
    if (stop) onStop()
    stop
}

/** Ctrl+K opens [onSearch] while there is something to search ([available]). */
internal fun Modifier.searchOnCtrlK(available: () -> Boolean, onSearch: () -> Unit): Modifier = onPreviewKeyEvent { e ->
    val search = e.chatShortcut() == ChatShortcut.Search && available()
    if (search) onSearch()
    search
}

/** Each new [searchKey] above [SEARCH_KEY_NONE] opens [onSearch] once, even when home comes back with the same key. */
@Composable
internal fun SearchOnKey(searchKey: Int, onSearch: () -> Unit) {
    val searched = rememberSaveable { mutableIntStateOf(searchKey) }
    val search by rememberUpdatedState(onSearch)
    LaunchedEffect(searchKey) {
        if (searchKey > SEARCH_KEY_NONE && searchKey != searched.intValue) search()
        searched.intValue = searchKey
    }
}

private const val SEARCH_KEY_NONE = 0
