package dev.locus.core.linux

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A program started for a caller that's cancelled is always stopped (#533): while it starts, and while its output is read. */
class PipedLifeTest {
    @Test
    fun `a caller cancelled while the program starts gets it stopped, not left running`() = runBlocking {
        val stopped = mutableListOf<String>()
        val caller = async {
            val me = coroutineContext.job
            PipedLife.startOwned(
                start = {
                    // The user taps Stop while proot starts: the caller is cancelled mid-hop.
                    me.cancel()
                    withContext(Dispatchers.IO) { "agent" }
                },
                stop = { stopped += it },
            )
        }
        assertFailsWith<CancellationException> { caller.await() }
        assertEquals(listOf("agent"), stopped)
    }

    @Test
    fun `nothing starts for a caller already cancelled, and a live caller gets its program`() = runBlocking {
        var starts = 0
        val late = async { coroutineContext.job.cancel(); PipedLife.startOwned(start = { starts++; "x" }, stop = {}) }
        assertFailsWith<CancellationException> { late.await() }
        assertEquals(0, starts)
        assertEquals("ok", PipedLife.startOwned(start = { withContext(Dispatchers.IO) { "ok" } }, stop = { error("not stopped") }))
    }

    /** Output that blocks until [close]: a program that says nothing and doesn't end by itself. */
    private class Silent : InputStream() {
        private val closed = CountDownLatch(1)
        val reading = CountDownLatch(1)

        override fun read(): Int {
            reading.countDown()
            closed.await(30, TimeUnit.SECONDS)
            return -1
        }

        override fun close() = closed.countDown()
    }

    @Test
    fun `a cancelled reader stops the program at once, which ends the blocking read`() = runBlocking {
        val output = Silent()
        var stops = 0
        val done = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            try {
                PipedLife.readStoppable(stop = { stops++; output.close() }) { output.read() }
            } finally {
                done.complete(Unit)
            }
        }
        assertTrue(output.reading.await(5, TimeUnit.SECONDS))
        job.cancel()
        // Without the stop the read would block for its 30 seconds.
        withTimeout(5_000) { done.await() }
        assertEquals(1, stops)
    }

    @Test
    fun `a read the stop breaks off with an error is still a cancellation, and a live caller sees the error`() = runBlocking<Unit> {
        val output = Silent()
        val seen = CompletableDeferred<Throwable?>()
        val job = launch(Dispatchers.Default) {
            seen.complete(
                runCatching { PipedLife.readStoppable<Unit>(stop = { output.close() }) { output.read(); throw IOException("Stream closed") } }.exceptionOrNull(),
            )
        }
        assertTrue(output.reading.await(5, TimeUnit.SECONDS))
        job.cancel()
        assertIs<CancellationException>(withTimeout(5_000) { seen.await() })

        val error = assertFailsWith<IOException> { PipedLife.readStoppable<Unit>(stop = {}) { throw IOException("Broken pipe") } }
        assertEquals("Broken pipe", error.message)
    }
}
