package dev.locus

import android.app.Application
import android.view.KeyEvent
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Keys nothing on screen took, beside home and elsewhere (docs/design/adaptive-layout.md, "Keyboard"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PaneKeysTest {
    private fun down(code: Int, meta: Int = 0, repeat: Int = 0) = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, code, repeat, meta)
    private val ctrl = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON

    @Test
    fun `beside home Esc stays in the app and Ctrl+K asks home to search`() {
        val keys = PaneKeys().apply { shown = 1 }
        assertTrue(keys.unhandled(down(KeyEvent.KEYCODE_ESCAPE)))
        assertTrue(keys.unhandled(down(KeyEvent.KEYCODE_K, ctrl)))
        assertEquals(1, keys.search)
        // Held down: one search, not one per repeat.
        assertFalse(keys.unhandled(down(KeyEvent.KEYCODE_K, ctrl, repeat = 1)))
        assertEquals(1, keys.search)
        assertFalse(keys.unhandled(down(KeyEvent.KEYCODE_A)))
    }

    @Test
    fun `one screen at a time, Esc is back as it always was`() {
        val keys = PaneKeys()
        assertFalse(keys.unhandled(down(KeyEvent.KEYCODE_ESCAPE)))
        assertFalse(keys.unhandled(down(KeyEvent.KEYCODE_K, ctrl)))
        assertEquals(0, keys.search)
    }
}
