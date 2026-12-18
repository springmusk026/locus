package dev.locus.core.linux

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [CommandOutput.awaitEnd] waits for a command's exit without polling it. Before, it asked `exitValue()` every
 * 100 ms for the command's whole life (300 times during a 30 s command); now it asks no times at all.
 */
class CommandWaitTest {
    /** A command that runs until [exit] (or [destroy]), counting how often it's asked whether it ended. */
    private class Counted : Process() {
        val polls = AtomicInteger()
        val waiting = CountDownLatch(1)
        /** Counted down at the first question about its end, polled or waited for. */
        val asked = CountDownLatch(1)
        private val ended = CountDownLatch(1)
        @Volatile var destroyed = false

        fun exit() = ended.countDown()

        override fun getOutputStream() = ByteArrayOutputStream()
        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int {
            ended.await()
            return 0
        }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            waiting.countDown()
            asked.countDown()
            return ended.await(timeout, unit)
        }
        override fun exitValue(): Int {
            polls.incrementAndGet()
            asked.countDown()
            if (ended.count > 0) throw IllegalThreadStateException()
            return 0
        }
        override fun destroy() {
            destroyed = true
            ended.countDown()
        }
    }

    @Test
    fun `a command is waited for without being polled`() = runBlocking {
        val process = Counted()
        val end = async(Dispatchers.Default) {
            CommandOutput.awaitEnd(process, timeoutMs = 120_000, graceMs = 5_000, stop = { it.destroy() }) { it.readBytes().size }
        }
        assertTrue(process.asked.await(10, TimeUnit.SECONDS))
        process.exit()
        val ended = withTimeout(10_000) { end.await() }

        assertTrue(ended.exited)
        assertFalse(process.destroyed)
        assertEquals(0, process.polls.get())
    }

    @Test
    fun `cancelled while it waits, the command is stopped`() = runBlocking {
        val process = Counted()
        val end = async(Dispatchers.Default) {
            CommandOutput.awaitEnd(process, timeoutMs = 120_000, graceMs = 5_000, stop = { it.destroy() }) { it.readBytes().size }
        }
        assertTrue(process.waiting.await(10, TimeUnit.SECONDS))
        withTimeout(10_000) {
            end.cancel()
            end.join()
        }
        assertTrue(end.isCancelled)
        assertTrue(process.destroyed)
    }

    @Test
    fun `a command that outlives its timeout is stopped and reported as not exited`() = runBlocking {
        val process = Counted()
        val ended = withTimeout(10_000) {
            CommandOutput.awaitEnd(process, timeoutMs = 50, graceMs = 1_000, stop = { it.destroy() }) { it.readBytes().size }
        }
        assertFalse(ended.exited)
        assertTrue(process.destroyed)
    }
}
