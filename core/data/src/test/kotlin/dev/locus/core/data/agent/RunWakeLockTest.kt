package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalOrigin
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
    fun `the need is checked afresh before each re-arm, and the lock comes back with it`() = runTest {
        val lock = FakeLock()
        var needed = true
        val job = launch { RunWakeLock(lock, timeoutMs = 600, refreshMs = 240).holdWhile(MutableStateFlow(true), stillNeeded = { needed }) }
        runCurrent()
        assertTrue(lock.held)
        needed = false // the flow went quiet on "true", but nothing needs the CPU any more
        advanceTimeBy(241)
        assertFalse(lock.held, "let go at the next check, not kept alive by the last emission")
        needed = true
        advanceTimeBy(240)
        assertTrue(lock.held, "taken again when work resumes")
        job.cancel()
    }

    @Test
    fun `one stretch is capped, however long the flow says yes`() = runTest {
        val lock = FakeLock()
        val job = launch { RunWakeLock(lock, timeoutMs = 600, refreshMs = 240, maxHold = { 1_200 }, minArmMs = 1, elapsedMs = { testScheduler.currentTime }).holdWhile(MutableStateFlow(true)) }
        advanceTimeBy(10_000)
        // Every 240, the last ones clamped to what is left of the 1 200; then it is let go and not taken again.
        assertEquals(listOf(600, 600, 600, 480, 240).map { "acquire($it)" }, lock.events.filter { it.startsWith("acquire") })
        assertFalse(lock.held)
        job.cancel()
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

        assertFalse(runNeedsCpu(activeCount = 0, externalWorking = 0, states = emptyList()), "idle")
        assertTrue(runNeedsCpu(1, 0, listOf(working)))
        assertFalse(runNeedsCpu(1, 0, listOf(asking)), "waiting for an approval: nothing to compute")
        assertFalse(runNeedsCpu(2, 0, listOf(question, paused)))
        assertTrue(runNeedsCpu(2, 0, listOf(asking, working)), "one chat working is enough")
        assertTrue(runNeedsCpu(1, 0, listOf(asking.copy(helpers = 1))), "a helper still works for the waiting chat")
        assertTrue(runNeedsCpu(1, 0, listOf(RunState(running = false))), "work with no running chat (a summary starting) counts")

        // A helper waiting on its own approval isn't working: the chat waits overnight with the phone asleep.
        val helperAsks = approval.copy(callId = "call-2", origin = ApprovalOrigin("h1", "Researcher"))
        assertFalse(runNeedsCpu(1, 0, listOf(asking.copy(helpers = 1, approvals = listOf(approval, helperAsks)))))
        assertTrue(runNeedsCpu(1, 0, listOf(asking.copy(helpers = 2, approvals = listOf(approval, helperAsks)))), "the other helper works")
        // A background helper of a chat whose own turn ended counts, even while another chat waits.
        assertTrue(runNeedsCpu(2, 0, listOf(asking, RunState(running = false, helpers = 1))))
        assertFalse(runNeedsCpu(1, 0, listOf(RunState(running = false, helpers = 1, approvals = listOf(helperAsks)))))
        assertTrue(runNeedsCpu(0, 1, emptyList()), "a coding agent's turn that works")
    }

    @Test
    fun `a scheduled run never keeps the run lock held (#748)`() {
        val asking = RunState(running = true, approvals = listOf(approval))
        val scheduled = RunState(running = true, scheduled = true)
        // The user's chat waits on an approval while a scheduled task works under its own WorkManager wake lock.
        // A scheduled run's job is a quiet slot: activeCount counts only the user's chat.
        assertFalse(runNeedsCpu(1, 0, listOf(asking, scheduled)))
        assertFalse(runNeedsCpu(0, 0, listOf(scheduled)), "only a scheduled run")
        // Its helpers are in activeCount but are its own work, not work that shows in no chat.
        assertFalse(runNeedsCpu(2, 0, listOf(scheduled.copy(helpers = 2)), scheduledHelpers = 2))
        assertFalse(runNeedsCpu(3, 0, listOf(asking, scheduled.copy(helpers = 2)), scheduledHelpers = 2))
        // Work besides it still counts: the user's working chat, or work that shows in no chat (a summary starting).
        assertTrue(runNeedsCpu(1, 0, listOf(RunState(running = true), scheduled)))
        assertTrue(runNeedsCpu(3, 0, listOf(scheduled.copy(helpers = 2)), scheduledHelpers = 2), "one more than its helpers")
        assertTrue(runNeedsCpu(0, 1, listOf(scheduled)), "a coding agent's turn")
    }

    @Test
    fun `a scheduled run's helper starting or ending doesn't take the run lock for a moment (#748)`() {
        val scheduled = RunState(running = true, scheduled = true)
        // Starting: activeCount has the helper, RunState.helpers (from the helpers' states) doesn't yet.
        assertFalse(runNeedsCpu(1, 0, listOf(scheduled), scheduledHelpers = 1))
        // Ending: RunState.helpers dropped with its status, its result (and activeCount) not yet.
        assertFalse(runNeedsCpu(2, 0, listOf(scheduled.copy(helpers = 1)), scheduledHelpers = 2))
        // The other way round: its result is in, RunState.helpers still says one works.
        assertFalse(runNeedsCpu(0, 0, listOf(scheduled.copy(helpers = 1)), scheduledHelpers = 0))
    }
}
