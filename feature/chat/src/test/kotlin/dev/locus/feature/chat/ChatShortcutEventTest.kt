package dev.locus.feature.chat

import android.view.KeyEvent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent

/** Real key events as Android sends them: the repeat count and key up reach [chatShortcut]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatShortcutEventTest {
    private val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    private fun event(action: Int, code: Int, repeat: Int = 0, meta: Int = ctrl) = ComposeKeyEvent(KeyEvent(0L, 0L, action, code, repeat, meta))

    @Test
    fun `ctrl and enter sends on the first press only, not on its autorepeat or key up`() {
        assertEquals(ChatShortcut.Send, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER).chatShortcut())
        assertNull(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, repeat = 1).chatShortcut())
        assertNull(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, repeat = 12).chatShortcut())
        assertNull(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER).chatShortcut())
    }

    @Test
    fun `ctrl and k is the search shortcut once`() {
        assertEquals(true, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K).isSearchShortcut())
        assertEquals(false, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K, repeat = 1).isSearchShortcut())
        assertEquals(false, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K, meta = 0).isSearchShortcut())
    }
}
