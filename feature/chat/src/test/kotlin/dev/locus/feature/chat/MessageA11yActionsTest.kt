package dev.locus.feature.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import dev.locus.core.model.Branch
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** TalkBack's Actions menu on a user message and on a reply mirrors their menus; a user turn is a heading. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w360dp-h800dp-mdpi")
class MessageA11yActionsTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val host = A11yHost(compose)

    @Before fun setUp() = host.register()

    @After fun tearDown() = host.close()

    private val normal = listOf("Copy", "Edit", "Fork into new chat", "Repeat as a task")

    @Test
    fun `a user message offers Copy, Edit, Fork and Repeat as a task`() {
        host.show { UserBubble("Hello there", emptyList(), onEdit = {}, onRepeatAsTask = {}) }
        assertEquals(normal, host.labels())
    }

    @Test
    fun `in an archive only Copy is offered`() {
        host.show { UserBubble("Hello there", emptyList(), onEdit = {}, archive = true, onRepeatAsTask = {}) }
        assertEquals(listOf("Copy"), host.labels())
    }

    @Test
    fun `no Edit while the agent works`() {
        host.show { UserBubble("Hello there", emptyList(), onEdit = {}, branchEnabled = false, onRepeatAsTask = {}) }
        assertEquals(listOf("Copy", "Fork into new chat", "Repeat as a task"), host.labels())
    }

    @Test
    fun `no Repeat as a task where it isn't offered`() {
        host.show { UserBubble("Hello there", emptyList(), onEdit = {}) }
        assertEquals(listOf("Copy", "Edit", "Fork into new chat"), host.labels())
    }

    @Test
    fun `Rewind and Summarise join when available, and only when the menu would enable them`() {
        host.show {
            UserBubble("Hello there", emptyList(), onEdit = {}, historyActions = HistoryA11y(MessageActions(), running = false, onRewind = {}, onSummarise = {}))
        }
        assertEquals(listOf("Copy", "Edit", "Fork into new chat", "Rewind here", "Summarise from here"), host.labels())
    }

    @Test
    fun `Leave out of the context joins last, says Include again once left out, and goes while running`() {
        val asked = mutableListOf<Boolean>()
        fun item(out: Boolean, running: Boolean = false, off: SummariseUnavailable? = null) = LeaveOutItem(out, running, off) { asked += it }
        var shown by mutableStateOf(item(out = false))
        host.show {
            UserBubble("Hello there", emptyList(), onEdit = {}, historyActions = HistoryA11y(MessageActions(), shown.running, onRewind = {}, onSummarise = {}, leaveOut = shown))
        }
        fun labels(item: LeaveOutItem): List<String> {
            shown = item
            compose.waitForIdle()
            return host.labels()
        }
        assertEquals("Leave out of the context", labels(item(out = false)).last())
        host.invoke("Leave out of the context")
        assertEquals("Include again", labels(item(out = true)).last())
        host.invoke("Include again")
        assertEquals(listOf(true, false), asked)
        assertEquals("Fork into new chat", labels(item(out = false, running = true)).last())
        assertEquals("Summarise from here", labels(item(out = false, off = SummariseUnavailable.SUMMARISED)).last())
    }

    @Test
    fun `history actions are left out while running`() {
        host.show {
            UserBubble("Hello there", emptyList(), onEdit = {}, historyActions = HistoryA11y(MessageActions(), running = true, onRewind = {}, onSummarise = {}))
        }
        assertEquals(listOf("Copy", "Edit", "Fork into new chat"), host.labels())
    }

    @Test
    fun `invoking Edit, Fork and Rewind calls their handlers`() {
        val calls = mutableListOf<String>()
        host.show {
            UserBubble(
                "Hello there", emptyList(), onEdit = { calls += "edit" }, onFork = { calls += "fork" },
                historyActions = HistoryA11y(MessageActions(), running = false, onRewind = { calls += "rewind" }, onSummarise = { calls += "summarise" }),
            )
        }
        host.invoke("Edit")
        host.invoke("Fork into new chat")
        host.invoke("Rewind here")
        assertEquals(listOf("edit", "fork", "rewind"), calls)
    }

    @Test
    fun `a user turn is a heading`() {
        host.show { UserBubble("Hello there", emptyList(), onEdit = {}) }
        assertTrue(host.isHeading("Hello there"))
    }

    @Test
    fun `a mid-task bubble is not a heading`() {
        host.show { UserBubble("Also add tests", emptyList(), onEdit = {}, midTask = true) }
        assertFalse(host.isHeading("Also add tests"))
    }

    @Test
    fun `an archived user turn is still a heading`() {
        host.show { UserBubble("Hello there", emptyList(), onEdit = {}, archive = true) }
        assertTrue(host.isHeading("Hello there"))
    }

    private val turn = TurnBranch("u1", Branch(0, listOf("u1")), last = true)

    @Test
    fun `a reply offers Regenerate with a turn and branches enabled`() {
        host.show { AssistantText("An answer.", turn = turn) }
        assertEquals(
            listOf("Copy", "Regenerate", "Read aloud", "Share as Markdown", "Share as image", "Fork into new chat", "What was sent"),
            host.labels(),
        )
    }

    @Test
    fun `no Regenerate, Fork, history or What was sent in an archive`() {
        host.show { AssistantText("An answer.", turn = turn, archive = true) }
        assertEquals(listOf("Copy", "Read aloud", "Share as Markdown", "Share as image"), host.labels())
    }

    @Test
    fun `no Regenerate while a run is going`() {
        host.show { AssistantText("An answer.", turn = turn, branchEnabled = false) }
        assertFalse("Regenerate" in host.labels())
    }

    @Test
    fun `Stop reading replaces Read aloud while reading`() {
        host.show { AssistantText("An answer.", reading = true) }
        assertTrue("Stop reading" in host.labels() && "Read aloud" !in host.labels())
    }

    @Test
    fun `invoking Regenerate calls onRegenerate with the turn's start`() {
        val seen = mutableListOf<String>()
        host.show { AssistantText("An answer.", turn = turn, onRegenerate = { seen += it }) }
        host.invoke("Regenerate")
        assertEquals(listOf("u1"), seen)
    }

    @Test
    fun `Save as workflow appears only when offered`() {
        var saved = 0
        host.show { AssistantText("An answer.", onSaveWorkflow = { saved++ }) }
        assertTrue("Save as workflow" in host.labels())
        host.invoke("Save as workflow")
        assertEquals(1, saved)
    }
}
