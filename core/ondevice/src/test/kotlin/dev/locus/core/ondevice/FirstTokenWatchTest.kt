package dev.locus.core.ondevice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** When a chat is told its on-device model has shown nothing, with a pretend engine on virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class FirstTokenWatchTest {
    private val limit = FirstTokenWatch.SILENT_AFTER
    private val tracker = EngineStatusTracker()
    private val served = ServedReply("chat", "gemma")

    private fun TestScope.watch() = FirstTokenWatch(backgroundScope)

    private fun TestScope.passes(time: kotlin.time.Duration) {
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun `a loaded model silent for the limit is told, and its first token takes that back`() = runTest {
        val watch = watch()
        val firstToken = CompletableDeferred<Unit>()
        val reply = launch {
            tracker.reply(watch, served, load = {}) {
                firstToken.await()
                watch.over()
                delay(10.minutes)
            }
        }
        passes(limit - 1.seconds)
        assertNull(watch.silent.value)
        passes(1.seconds)
        assertEquals(served, watch.silent.value)
        // Told, not stopped.
        passes(30.minutes)
        assertTrue(reply.isActive)
        firstToken.complete(Unit)
        runCurrent()
        assertNull(watch.silent.value)
        // A pause later in the reply isn't a missing first token.
        passes(5.minutes)
        assertNull(watch.silent.value)
        reply.cancelAndJoin()
    }

    @Test
    fun `the time loading takes doesn't count`() = runTest {
        val watch = watch()
        val reply = launch { tracker.reply(watch, served, load = { delay(10.minutes) }) { awaitCancellation() } }
        passes(10.minutes)
        assertTrue(tracker.status.value.busy, "loaded, and on the reply")
        assertNull(watch.silent.value)
        passes(limit - 1.seconds)
        assertNull(watch.silent.value)
        passes(1.seconds)
        assertEquals(served, watch.silent.value)
        reply.cancelAndJoin()
    }

    @Test
    fun `a stopped or failed reply takes the notice with it`() = runTest {
        val watch = watch()
        val stopped = launch { tracker.reply(watch, served, load = {}) { awaitCancellation() } }
        passes(limit)
        assertEquals(served, watch.silent.value)
        stopped.cancelAndJoin()
        assertNull(watch.silent.value)
        assertFalse(tracker.status.value.busy)

        assertFailsWith<IllegalStateException> { tracker.reply(watch, served, load = {}) { delay(1.seconds); error("engine failed") } }
        passes(limit * 2)
        assertNull(watch.silent.value)
    }

    @Test
    fun `each step of a task waits afresh, and a request no chat shows isn't watched`() = runTest {
        val watch = watch()
        repeat(3) { tracker.reply(watch, served, load = {}) { delay(limit - 1.seconds); assertNull(watch.silent.value) } }
        tracker.reply(watch, null, load = {}) { delay(limit * 2); assertNull(watch.silent.value) }
    }
}
