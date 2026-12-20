package dev.locus.feature.chat

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The status line's state survives a rotation (#700): a run that ends meanwhile is still announced after it. */
class ChatStatusSaverTest {
    private val scope = SaverScope { true }
    private val running = ChatRunMoment(running = true, replyKey = "a1")
    private val replied = ChatRunMoment(running = false, replyKey = "a2")

    private fun words(s: ChatStatus) = if (s == ChatStatus.ReplyReady) "Reply ready" else s.toString()

    private fun saved(chatId: String?, state: ChatStatusState): Any = with(chatStatusSaver(chatId)) { scope.save(state)!! }

    private fun restored(chatId: String?, saved: Any): ChatStatusState? = chatStatusSaver(chatId).restore(saved)

    @Test
    fun `a run that ends during a rotation still says Reply ready after the state is restored`() {
        val before = ChatStatusState()
        before.feed(running, now = 0) { words(it) }
        val after = assertNotNull(restored("c1", saved("c1", before)))

        // The rotation: the run ended and its reply was saved while the screen was being rebuilt.
        after.feed(replied, now = 1_000) { words(it) }

        assertEquals("Reply ready", after.line?.text)
    }

    @Test
    fun `without the saved state the run that ended during a rotation is how the chat opened, and says nothing`() {
        val fresh = ChatStatusState()
        fresh.feed(replied, now = 1_000) { words(it) }
        assertNull(fresh.line)
    }

    @Test
    fun `a restored state keeps counting its lines and what it already said`() {
        val before = ChatStatusState()
        before.feed(running, now = 0) { words(it) }
        before.feed(replied, now = 10) { words(it) }
        val after = assertNotNull(restored("c1", saved("c1", before)))
        assertEquals(before.line, after.line)
        after.feed(running, now = 20) { words(it) }
        after.feed(replied.copy(replyKey = "a3"), now = 30) { words(it) }
        assertEquals(before.line!!.serial + 1, after.line?.serial, "the second line is a new event, on the other node")
    }

    @Test
    fun `another chat's saved state isn't taken`() {
        val before = ChatStatusState()
        before.feed(running, now = 0) { words(it) }
        assertNull(restored("c2", saved("c1", before)))
    }
}
