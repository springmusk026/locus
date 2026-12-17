package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalRequest
import dev.locus.core.agent.BudgetLimit
import dev.locus.core.agent.tools.UserQuestion
import dev.locus.core.model.ToolRisk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The run wake lock (docs/design/stay-awake.md): held only while needed, always with a timeout, always released. */
@OptIn(ExperimentalCoroutinesApi::class)
class RunWakeLockTest {

    /** Records what a platform wake lock would see. */
    private class FakeLock : WakeLockHandle {
        val events = mutableListOf<String>()
        var held = false
        override fun acquire(timeoutMs: Long) {
            events += "acquire($timeoutMs)"
            held = true
        }
        override fun release() {
            events += "release"
            held = false
        }
    }

    @Test
    fun `held with a timeout while a run works, re-armed before it runs out, released when it ends`() = runTest {
        val lock = FakeLock()
        val needed = MutableStateFlow(false)
        val job = launch { RunWakeLock(lock, timeoutMs = 600, refreshMs = 240).holdWhile(needed) }
        runCurrent()
        assertTrue(lock.events.isEmpty(), "nothing is held while nothing runs")

        needed.value = true
        runCurrent()
        assertEquals(listOf("acquire(600)"), lock.events)
        advanceTimeBy(500)
        assertEquals(3, lock.events.count { it == "acquire(600)" }, "re-armed every 240 ms, so it never lapses mid-run")

        needed.value = false
        runCurrent()
        assertFalse(lock.held)
        assertEquals("release", lock.events.last())
        advanceTimeBy(5_000)
        assertEquals("release", lock.events.last(), "and not taken again until another run")
        job.cancel()
    }

    @Test
    fun `cancelling the holder (the service ends) releases it`() = runTest {
        val lock = FakeLock()
        val job = launch { RunWakeLock(lock).holdWhile(MutableStateFlow(true)) }
        runCurrent()
        assertTrue(lock.held)
        job.cancel()
        runCurrent()
        assertFalse(lock.held)
        assertEquals("release", lock.events.last())
    }

    @Test
    fun `a failing source releases it and the failure still surfaces`() = runTest {
        val lock = FakeLock()
        val source = flow {
            emit(true)
            kotlinx.coroutines.delay(100)
            throw IllegalStateException("runner went away")
        }
        assertFailsWith<IllegalStateException> { RunWakeLock(lock).holdWhile(source) }
        assertFalse(lock.held)
        assertEquals(listOf("acquire(${RunWakeLock.TIMEOUT_MS})", "release"), lock.events)
    }

    @Test
    fun `a release that throws doesn't leak the cancellation or crash the service`() = runTest {
        val lock = object : WakeLockHandle {
            var acquired = 0
            override fun acquire(timeoutMs: Long) { acquired++ }
            override fun release() = throw IllegalStateException("WakeLock under-locked")
        }
        val job = launch { RunWakeLock(lock).holdWhile(MutableStateFlow(true)) }
        runCurrent()
        job.cancel()
        runCurrent()
        assertTrue(job.isCancelled)
        assertEquals(1, lock.acquired)
    }

    @Test
    fun `the timeout is short and the refresh comes well before it`() {
        assertTrue(RunWakeLock.TIMEOUT_MS <= 15 * 60 * 1000L)
        assertTrue(RunWakeLock.REFRESH_MS * 2 <= RunWakeLock.TIMEOUT_MS)
    }

    private val approval = ApprovalRequest("c", "call-1", "run_command", ToolRisk.EXECUTE, "Run ls", "{}")

    @Test
    fun `a run needs the CPU unless every run waits on the user`() {
        val working = RunState(running = true)
        val asking = RunState(running = true, approvals = listOf(approval))
        val question = RunState(running = true, questions = listOf(UserQuestion("c", "q", "Which?")))
        val paused = RunState(running = true, budgetPause = BudgetPause(BudgetLimit.TOKENS, "Budget reached"))

        assertFalse(runNeedsCpu(activeCount = 0, externalActive = 0, states = emptyList()), "idle")
        assertTrue(runNeedsCpu(1, 0, listOf(working)))
        assertFalse(runNeedsCpu(1, 0, listOf(asking)), "waiting for an approval: nothing to compute")
        assertFalse(runNeedsCpu(2, 0, listOf(question, paused)))
        assertTrue(runNeedsCpu(2, 0, listOf(asking, working)), "one chat working is enough")
        assertTrue(runNeedsCpu(1, 0, listOf(asking.copy(helpers = 1))), "a helper still works for the waiting chat")
        assertTrue(runNeedsCpu(1, 0, listOf(RunState(running = false))), "work with no running chat (a scheduled run starting) counts")
        assertTrue(runNeedsCpu(0, 1, emptyList()), "a coding agent's turn always does")
    }
}
