package dev.locus.feature.chat

import androidx.compose.ui.input.key.Key
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** A hardware keyboard's shortcuts in the chats and on home (docs/design/adaptive-layout.md, "Keyboard"). */
class ChatShortcutTest {

    @Test
    fun `ctrl and enter, on either enter key, is send`() {
        assertEquals(ChatShortcut.Send, chatShortcutFor(Key.Enter, ctrl = true))
        assertEquals(ChatShortcut.Send, chatShortcutFor(Key.NumPadEnter, ctrl = true))
    }

    @Test
    fun `plain enter is left to the box`() {
        assertNull(chatShortcutFor(Key.Enter, ctrl = false))
        assertNull(chatShortcutFor(Key.NumPadEnter, ctrl = false))
        // Shift+Enter is the box's too, and so is Ctrl+Shift+Enter.
        assertNull(chatShortcutFor(Key.Enter, ctrl = false, shift = true))
        assertNull(chatShortcutFor(Key.Enter, ctrl = true, shift = true))
    }

    @Test
    fun `ctrl and k is search, k alone is typing`() {
        assertEquals(ChatShortcut.Search, chatShortcutFor(Key.K, ctrl = true))
        assertNull(chatShortcutFor(Key.K, ctrl = false))
        assertNull(chatShortcutFor(Key.K, ctrl = true, alt = true))
    }

    @Test
    fun `escape is stop, with no modifier`() {
        assertEquals(ChatShortcut.Stop, chatShortcutFor(Key.Escape, ctrl = false))
        assertNull(chatShortcutFor(Key.Escape, ctrl = true))
        assertNull(chatShortcutFor(Key.Escape, ctrl = false, meta = true))
    }

    @Test
    fun `other keys are no shortcut`() {
        assertNull(chatShortcutFor(Key.A, ctrl = true))
        assertNull(chatShortcutFor(Key.Spacebar, ctrl = true))
        assertNull(chatShortcutFor(Key.Backspace, ctrl = false))
    }

    @Test
    fun `a held key repeats nothing, so holding ctrl and enter sends once`() {
        assertEquals(ChatShortcut.Send, chatShortcutFor(Key.Enter, ctrl = true, repeat = 0))
        assertNull(chatShortcutFor(Key.Enter, ctrl = true, repeat = 1))
        assertNull(chatShortcutFor(Key.K, ctrl = true, repeat = 3))
        assertNull(chatShortcutFor(Key.Escape, ctrl = false, repeat = 1))
    }
}
