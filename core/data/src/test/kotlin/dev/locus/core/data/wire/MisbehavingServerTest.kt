package dev.locus.core.data.wire

import dev.locus.core.data.agent.RunNote
import dev.locus.core.data.wire.WireChat.Companion.NEXT
import dev.locus.core.data.wire.WireChat.Companion.SAVED
import dev.locus.core.data.wire.WireChat.Companion.SAVING
import dev.locus.core.data.wire.WireChat.Companion.eachFormat
import dev.locus.core.data.wire.WireChat.Companion.good
import dev.locus.core.llm.StreamIdle
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The four provider formats against a server that misbehaves, over real sockets and the app's real HTTP client (#875,
 * docs/TESTING.md "Providers that misbehave"). Every test runs the same script for each format ([WireChat]), and the
 * server refuses a request the real provider would ([WireFormat.problems]). After each fault: one clear message, no
 * text twice, no half call run, and the next message works.
 */
class MisbehavingServerTest {
    @Test
    fun `a chat with a picture, thinking, a tool call, a stop and a next message is one the provider accepts throughout`() = eachFormat {
        open()
        server.answers += listOf(good(format, SAVING), good(format, SAVED))
        send("Save a note about this picture.", picture())
        assertNull(over(requests = 2).error)
        assertSavedOnce()
        assertEquals(listOf(THOUGHT.trim()), thoughts())
        assertTrue(server.requests.all { WireChat.PNG in it.body }, "the picture went out whole")

        // Stopped in the middle: the connection is closed, so the provider stops writing (and billing) too.
        val silence = Step.Silence()
        server.answers += Answer(listOf(Step.Send(format.stream(NEXT).body), silence))
        send("Tell me more.")
        streaming(NEXT.text)
        stop()
        silence.hungUp.await()
        assertNull(over(requests = 3).error)

        assertNextMessageWorks()
        assertEquals(emptyList(), notes.toList())
    }

    @Test
    fun `a fault is said once, tried again and leaves one whole reply`() = Fault.entries.forEach { fault ->
        eachFormat {
            open()
            val seen = CompletableDeferred<Unit>()
            server.answers += listOf(fault.answer(format, SAVING, seen), good(format, SAVING), good(format, SAVED))
            send("Save a note.")
            if (fault.partial) streaming(SAVING.text)
            assertFalse(note.exists(), "$fault: nothing runs before the reply is complete")
            seen.complete(Unit)
            assertNull(over(requests = 3).error, "$fault")
            val wait = Fault.WAIT_SECONDS.toLong().takeIf { fault == Fault.RATE_LIMITED }
            val note = notes.single() as RunNote.Retrying
            assertEquals(RunNote.Retrying(note.dropped && fault.dropped, wait, attempt = 1), note, "$fault")
            assertTrue(server.requests[1].at - server.requests[0].at >= (wait ?: 1) * 1000, "$fault: waited as asked")
            assertSavedOnce()
            assertNextMessageWorks()
        }
    }

    @Test
    fun `a fault that stays ends in one clear message, and the next message works`() = Fault.entries.forEach { fault ->
        eachFormat {
            open()
            val seen = CompletableDeferred<Unit>().apply { complete(Unit) }
            repeat(TRIES) { server.answers += fault.answer(format, SAVING, seen) }
            send("Save a note.")
            val failed = over(requests = TRIES)
            val error = failed.error.orEmpty()
            assertClear(error, if (fault.dropped && "cut off" !in error) "The connection dropped" else format.config.name)
            assertEquals(TRIES, server.requests.size)
            assertEquals("", failed.streamingText)
            assertEquals(0, toolRuns)
            assertEquals(emptyList(), replies())
            assertShownOnce()
            assertNextMessageWorks()
        }
    }

    @Test
    fun `a slow first byte is waited for, and the app's own limits are as long as they are meant to be`() = eachFormat {
        open()
        val gate = CompletableDeferred<Unit>()
        val answer = good(format, NEXT)
        server.answers += Answer(answer.steps, before = listOf(Step.Wait(gate)))
        send("Think hard.")
        // Virtual minutes: a limit on the coroutines' clock would end the request here. OkHttp's are read off the wire.
        delay(10.minutes)
        assertTrue(state().running)
        gate.complete(Unit)
        assertNull(over(requests = 1).error)
        assertEquals(listOf(NEXT.text), replies())
        assertEquals(1, server.requests.size)
        assertEquals(emptyList(), notes.toList())
        timeouts.forEach {
            assertTrue(it.readMs > StreamIdle.SILENT_MS, "the stream's own, clearer limit comes first: ${it.readMs} ms")
            assertEquals(0, it.callMs, "a long answer isn't a hung one")
            assertTrue(it.connectMs in 1..60_000, "an address that doesn't answer is given up on: ${it.connectMs} ms")
        }
        assertNextMessageWorks()
    }

    @Test
    fun `a server that never answers is given up on and asked again`() = eachFormat {
        open()
        val silence = Step.Silence()
        server.answers += listOf(Answer(emptyList(), before = listOf(silence)), good(format, NEXT))
        impatient.set(1)
        send("Hello?")
        silence.hungUp.await()
        assertNull(over(requests = 2).error)
        assertEquals(listOf<RunNote>(RunNote.Retrying(dropped = true, waitSeconds = null, attempt = 1)), notes.toList())
        assertEquals(listOf(NEXT.text), replies())
        assertNextMessageWorks()
    }

    @Test
    fun `a server that stays silent ends in one clear message, and the next message works`() = eachFormat {
        open()
        repeat(TRIES) { server.answers += Answer(emptyList(), before = listOf(Step.Silence())) }
        impatient.set(TRIES)
        send("Hello?")
        val error = over(requests = TRIES).error.orEmpty()
        assertClear(error, "The connection dropped: the provider didn't answer in time")
        assertEquals(TRIES, server.requests.size)
        assertEquals(emptyList(), replies())
        assertNextMessageWorks()
    }

    @Test
    fun `one byte at a time, and a character split between two chunks, read as they were written`() = eachFormat {
        open()
        val saving = format.stream(SAVING).let { it.body + it.end }.toByteArray()
        val saved = format.stream(Reply("🎉")).let { it.body + it.end }
        val emoji = saved.substringBefore("🎉").toByteArray().size
        server.answers += Answer(listOf(Step.Send(saving, size = 1), Step.End))
        // Two of the four bytes, then the rest.
        server.answers += saved.toByteArray().let { Answer(listOf(Step.Send(it.copyOfRange(0, emoji + 2)), Step.Send(it.copyOfRange(emoji + 2, it.size)), Step.End)) }
        send("Save a note.")
        assertNull(over(requests = 2).error)
        assertEquals(listOf(SAVING.text, "🎉"), replies())
        assertEquals(listOf(THOUGHT.trim()), thoughts())
        assertEquals(WireChat.CONTENT, note.readText())
        assertEquals(emptyList(), notes.toList())
        assertNextMessageWorks()
    }

    @Test
    fun `a rate-limited key hands over to the backup key without a word`() = eachFormat {
        open("key-two-of-the-test")
        server.answers += listOf(format.error(429, Fault.MESSAGE, Fault.WAIT_SECONDS), good(format, NEXT))
        send("Hello?")
        assertNull(over(requests = 2).error)
        assertEquals(listOf(WireChat.KEY, "key-two-of-the-test"), server.requests.map(format::key))
        assertEquals(listOf(NEXT.text), replies())
        assertEquals(emptyList(), notes.toList())
        assertNextMessageWorks()
    }

    @Test
    fun `a switch of networks in the middle of a reply asks again on a new connection`() = eachFormat {
        open()
        val silence = Step.Silence()
        val half = format.stream(SAVING).body.substringBefore("second half")
        server.answers += listOf(Answer(listOf(Step.Send(half), silence)), good(format, SAVING), good(format, SAVED))
        send("Save a note.")
        streaming(SAVING.text)
        graph.networkSwitches.available("mobile")
        silence.hungUp.await()
        assertNull(over(requests = 3).error)
        assertNotEquals(server.requests[0].connection, server.requests[1].connection)
        assertEquals(listOf<RunNote>(RunNote.Retrying(dropped = true, waitSeconds = null, attempt = 1)), notes.toList())
        assertSavedOnce()
        assertNextMessageWorks()
    }

    @Test
    fun `an idle connection the server closed isn't noticed by the user`() = eachFormat {
        open()
        val closed = CompletableDeferred<Unit>()
        val reply = format.stream(SAVED)
        server.answers += Answer(listOf(Step.Send(reply.body + reply.end), Step.EndAndHangUp(closed)))
        send("Hello?")
        assertNull(over(requests = 1).error)
        closed.await()
        assertNextMessageWorks()
        assertEquals(emptyList(), notes.toList())
        assertEquals(listOf(1, 2), server.requests.map { it.connection })
    }

    /** One sentence or two in plain words, saying [who] and nothing of the wire: no JSON, no class name, no address. */
    private fun assertClear(error: String, who: String) {
        assertTrue(who in error, error)
        assertFalse(Regex("""[{}\[\]<>]|Exception|https?:|\n|null""").containsMatchIn(error), error)
        assertTrue(error.length < 200, error)
    }

    private companion object {
        /** The first try and its three retries. */
        const val TRIES = 4
    }
}
