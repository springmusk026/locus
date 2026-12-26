package dev.locus

import android.app.Application
import dev.locus.core.data.fix.FixOpened
import dev.locus.core.testing.MainDispatcherRule
import dev.locus.core.testing.ViewModelHost
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A "Fix with …" chat being made when the phone turns is opened by the screen that shows then. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class FixOpeningTest {
    @get:Rule
    val main = MainDispatcherRule()

    @Test
    fun `a chat being made for a fix is opened by the screen that shows then, once`() = runTest {
        val host = ViewModelHost()
        val opening = host.add(FixOpening())
        val made = CompletableDeferred<FixOpened>()
        var runs = 0
        repeat(2) { opening.open { runs++; made.await() } }
        assertNull(opening.done.value)
        made.complete(FixOpened("chat-1", "draft", null))
        runCurrent()
        assertEquals("chat-1", assertNotNull(opening.done.value).opened?.chatId)
        assertEquals(1, runs)
        opening.shown()
        assertNull(opening.done.value)
        // One that fails says so, and the next tap works.
        opening.open { error("disk full") }
        runCurrent()
        assertNull(assertNotNull(opening.done.value).opened)
        host.clear()
    }
}
