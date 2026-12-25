package com.termux.terminal

import org.junit.Test
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What goes to the shell: writing never waits for the program, and nothing the user typed or pasted is lost. */
class SessionInputTest {
    private fun session() = TerminalSession("/bin/sh", "/", arrayOf("-sh"), emptyArray(), 100, QuietClient()).apply {
        mShellPid = 4242
        mEmulator = TerminalEmulator(this, 20, 5, 10, 20, 100, null)
    }

    /** Runs [block] on a thread of its own, as the main thread would: it must come back without a reader. */
    private fun returns(block: () -> Unit) {
        val writer = thread(isDaemon = true) { block() }
        writer.join(TimeUnit.SECONDS.toMillis(20))
        assertFalse(writer.isAlive, "still waiting")
    }

    private fun TerminalSession.pending(bytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while (out.size() < bytes) out.write(buffer, 0, mTerminalToProcessIOQueue.read(buffer))
        return out.toByteArray()
    }

    @Test
    fun `a large paste comes back at once and reaches the shell whole`() {
        val s = session()
        val text = (1..20_000).joinToString("\r") { "line $it" }
        returns { s.emulator.paste(text) }
        assertEquals(text, s.pending(text.length).decodeToString())
    }

    @Test
    fun `replies to a program stop at the backlog, and typing still goes through`() {
        val s = session()
        val query = "\u001b[6n".repeat(1_000).toByteArray()
        returns { repeat(100) { s.receive(query, query.size) } }
        returns { s.write("typed") }
        val reply = "\u001b[1;1R"
        val replies = PendingInput.MAX_REPLY_BACKLOG / reply.length
        assertEquals(reply.repeat(replies) + "typed", s.pending(replies * reply.length + 5).decodeToString())
        // Once the program has read them, it gets answers again.
        s.receive("\u001b[6n".toByteArray(), 4)
        assertEquals(reply, s.pending(reply.length).decodeToString())
    }

    @Test
    fun `pasting text with nothing to type in it does nothing`() {
        val s = session()
        s.emulator.paste("\u001b")
        s.emulator.paste("\u001b\u0085")
        s.write("a")
        assertEquals("a", s.pending(1).decodeToString())
    }

    @Test
    fun `reading in small parts keeps the order, and closing ends the reader`() {
        val input = PendingInput()
        assertTrue(input.write(byteArrayOf(9, 1, 2, 3, 9), 1, 3, false))
        assertTrue(input.write(byteArrayOf(4), 0, 1, false))
        val two = ByteArray(2)
        assertEquals(2, input.read(two))
        assertContentEquals(byteArrayOf(1, 2), two)
        assertEquals(2, input.read(two))
        assertContentEquals(byteArrayOf(3, 4), two)
        input.close()
        assertEquals(-1, input.read(two))
        assertFalse(input.write(byteArrayOf(5), 0, 1, false))
    }
}
