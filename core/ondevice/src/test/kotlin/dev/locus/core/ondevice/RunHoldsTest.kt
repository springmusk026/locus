package dev.locus.core.ondevice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Which model each agent run still going has used (#811): released when its job ends, never kept for a finished job. */
class RunHoldsTest {
    @Test fun `a run holds its model until its job completes`() {
        val holds = RunHolds()
        val run = Job()
        holds.hold(run, "gemma")
        assertEquals(mapOf<Job, String>(run to "gemma"), holds.held.value)
        run.complete()
        assertTrue(holds.held.value.isEmpty())
    }

    @Test fun `a cancelled or failed run lets go too`() {
        val holds = RunHolds()
        val stopped = Job()
        val failed = CompletableDeferred<Unit>()
        holds.hold(stopped, "gemma")
        holds.hold(failed, "gemma")
        stopped.cancel()
        failed.completeExceptionally(IllegalStateException("boom"))
        assertTrue(holds.held.value.isEmpty())
    }

    @Test fun `a job that has completed already is never kept`() {
        val holds = RunHolds()
        val done = Job().apply { complete() }
        holds.hold(done, "gemma")
        assertTrue(holds.held.value.isEmpty())
        holds.hold(done, "qwen")
        assertTrue(holds.held.value.isEmpty())
    }

    @Test fun `a run that moves to another model holds only the newest`() {
        val holds = RunHolds()
        val run = Job()
        holds.hold(run, "gemma")
        holds.hold(run, "gemma")
        holds.hold(run, "qwen")
        assertEquals(mapOf<Job, String>(run to "qwen"), holds.held.value)
        run.complete()
        assertTrue(holds.held.value.isEmpty(), "held once, released once, however many steps")
    }

    @Test fun `the loaded model is in use while any run holding it is going`() = runTest {
        val holds = RunHolds()
        val loaded = MutableStateFlow<String?>(null)
        val inUse = holds.holding(loaded)
        val first = Job()
        val second = Job()
        holds.hold(first, "gemma")
        assertFalse(inUse.first(), "nothing loaded")
        loaded.value = "gemma"
        assertTrue(inUse.first())
        holds.hold(second, "gemma")
        first.complete()
        assertTrue(inUse.first(), "the second run still uses it")
        loaded.value = "qwen"
        assertFalse(inUse.first(), "another model was loaded in its place")
        loaded.value = "gemma"
        second.complete()
        assertFalse(inUse.first())
    }

    @Test fun `runs ending on other threads while they hold never leave a job behind`() {
        val holds = RunHolds()
        val jobs = List(2_000) { Job() }
        val go = CountDownLatch(1)
        val workers = List(4) { worker ->
            thread {
                go.await()
                jobs.forEachIndexed { i, job ->
                    when ((i + worker) % 4) {
                        0, 1 -> holds.hold(job, "m${worker % 2}")
                        2 -> job.complete()
                        else -> holds.hold(job, "m")
                    }
                }
            }
        }
        go.countDown()
        workers.forEach { it.join() }
        jobs.forEach { it.complete() }
        assertTrue(holds.held.value.isEmpty())
    }
}
