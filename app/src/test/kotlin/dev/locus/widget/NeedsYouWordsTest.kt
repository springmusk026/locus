package dev.locus.widget

import android.app.Application
import android.content.res.Resources
import dev.locus.core.data.widget.NeedsYouKind
import dev.locus.core.data.widget.NeedsYouWidgetItem
import dev.locus.core.data.widget.NeedsYouWidgetModel
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The Needs you widget's words (docs/design/needs-you.md, "The widget"), in English and in the app's language. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NeedsYouWordsTest {
    private val res: Resources get() = RuntimeEnvironment.getApplication().resources

    @Test
    fun `the header counts, or says nothing needs you`() {
        assertEquals("3 things need you", NeedsYouWords.header(res, NeedsYouWidgetModel.Shown(3)))
        assertEquals("1 thing needs you", NeedsYouWords.header(res, NeedsYouWidgetModel.Shown(1)))
        assertEquals("Nothing needs you", NeedsYouWords.header(res, NeedsYouWidgetModel.Shown(0)))
        assertEquals("Needs you", NeedsYouWords.header(res, NeedsYouWidgetModel.Loading))
        assertEquals("Needs you", NeedsYouWords.header(res, NeedsYouWidgetModel.Failed))
    }

    @Test
    fun `the line under it while loading, after a failed read and with Lock Locus on`() {
        assertEquals("Loading…", NeedsYouWords.note(res, NeedsYouWidgetModel.Loading))
        assertEquals("Couldn't check what's waiting. Tap to open Locus.", NeedsYouWords.note(res, NeedsYouWidgetModel.Failed))
        assertEquals("Open Locus to see what's waiting.", NeedsYouWords.note(res, NeedsYouWidgetModel.Shown(2, hidden = true)))
        // Nothing waiting, or rows to show: no line.
        assertNull(NeedsYouWords.note(res, NeedsYouWidgetModel.Shown(0, hidden = true)))
        assertNull(NeedsYouWords.note(res, NeedsYouWidgetModel.Shown(0)))
    }

    @Test
    fun `each row's title and state`() {
        fun row(kind: NeedsYouKind, title: String? = "Trip to Lisbon", locked: Boolean = false) = NeedsYouWidgetItem(kind, title, locked, "a")
        assertEquals("Trip to Lisbon", NeedsYouWords.title(res, row(NeedsYouKind.APPROVAL)))
        // Locus's own stored titles are worded, as in the chat list.
        assertEquals("New chat", NeedsYouWords.title(res, row(NeedsYouKind.QUESTION, title = "New chat")))
        assertNull(NeedsYouWords.title(res, row(NeedsYouKind.APPROVAL, title = null)))
        assertEquals("Locked chat", NeedsYouWords.title(res, row(NeedsYouKind.WAITING, title = null, locked = true)))
        assertEquals(
            listOf("Needs your approval", "Asks you a question", "Paused at its budget", "Needs you to sign in", "Needs you in the browser", "Waiting for you", "Proposed an action", "New result"),
            NeedsYouKind.entries.map { NeedsYouWords.state(res, row(it)) },
        )
    }

    @Test
    @Config(qualifiers = "es")
    fun `in Spanish`() {
        assertEquals("3 cosas te necesitan", NeedsYouWords.header(res, NeedsYouWidgetModel.Shown(3)))
        assertEquals("Nada te necesita", NeedsYouWords.header(res, NeedsYouWidgetModel.Shown(0)))
        assertEquals("Chat bloqueado", NeedsYouWords.title(res, NeedsYouWidgetItem(NeedsYouKind.WAITING, null, true, "a")))
        assertEquals("Necesita tu aprobación", NeedsYouWords.state(res, NeedsYouWidgetItem(NeedsYouKind.APPROVAL, "x", false, "a")))
    }
}
