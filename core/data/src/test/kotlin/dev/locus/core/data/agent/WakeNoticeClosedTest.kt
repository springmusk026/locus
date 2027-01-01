package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Closing the wake-budget notice (docs/design/stay-awake.md): it stays closed in that chat until the budget has time
 * again. The runner, the wake lock and a real ledger are wired as [AgentService] wires them.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WakeNoticeClosedTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private class Store : WakeLockLedgerStore {
        private var text = ""
        private var pending = ""
        override fun read() = text
        override fun readPending() = pending
        override fun write(value: String, pending: String) {
            text = value
            this.pending = pending
        }
    }

    private object NoLock : WakeLockHandle {
        override fun acquire(timeoutMs: Long) = Unit
        override fun release() = Unit
    }

    private inner class Fixture(private val test: TestScope) {
        val graph = TestGraph(test.backgroundScope, settings, dispatcher = StandardTestDispatcher(test.testScheduler))
        val runner = graph.runner
        private val replies = mutableListOf<CompletableDeferred<Unit>>()
        val budget = WakeLockBudget(Store(), elapsedRealtime = { START + test.testScheduler.currentTime }) { START + test.testScheduler.currentTime }
        private var spent = false

        init {
            graph.http = {
                val gate = CompletableDeferred<Unit>().also { gate -> synchronized(replies) { replies += gate } }
                gate.await()
                respond(ScriptedProvider.text("Done."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
            // Today's 90 minutes, just used.
            budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        }

        /** What AgentService does while it lives. */
        fun service(): Job = test.backgroundScope.launch {
            launch { runner.states.collect { if (spent) runner.noteWakeBudgetSpent() } }
            RunWakeLock(
                NoLock, budget = budget, elapsedMs = { test.testScheduler.currentTime },
                onBudgetRoom = runner.wakeNotices::offerAgain,
                onStop = {
                    spent = it != null
                    if (spent) runner.noteWakeBudgetSpent() else runner.clearWakeBudgetNotice()
                },
            ).holdWhile(runner.states.map { all -> all.values.any { it.running } })
        }

        suspend fun chat() = graph.conversations.create(ScriptedProvider.config.id).id

        fun send(chat: String, text: String = "Go on") {
            runner.send(chat, text)
            test.runCurrent()
        }

        /** Every request held so far is answered, so the runs end. */
        fun finish() {
            synchronized(replies) { replies.toList() }.forEach { it.complete(Unit) }
            test.advanceTimeBy(1_000)
            test.runCurrent()
        }

        fun state(chat: String) = runner.states.value.getValue(chat)
        fun note(chat: String) = runner.states.value[chat]?.takeIf { it.notice != null }?.noticeNote
    }

    @Test
    fun `closed while the run goes on, it stays closed through more state changes and in the chat's next turn`() = runTest {
        val f = Fixture(this)
        f.service()
        val chat = f.chat()
        f.send(chat)
        assertEquals(RunNote.WakeBudgetSpent(), f.note(chat))

        f.runner.dismissMessages(chat)
        runCurrent()
        assertNull(f.state(chat).notice)
        f.runner.send(chat, "And this")
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(true, f.state(chat).running)
        assertNull(f.state(chat).notice)

        f.finish()
        f.finish()
        assertEquals(false, f.state(chat).running)
        f.send(chat, "Next turn")
        assertEquals(true, f.state(chat).running)
        assertNull(f.state(chat).notice, "a new turn while the budget is still spent doesn't say it again")
        f.finish()
    }

    @Test
    fun `another chat still says it once`() = runTest {
        val f = Fixture(this)
        f.service()
        val a = f.chat()
        val b = f.chat()
        f.send(a)
        f.runner.dismissMessages(a)
        f.send(b)
        assertNull(f.note(a))
        assertEquals(RunNote.WakeBudgetSpent(), f.note(b))
        f.finish()
    }

    @Test
    fun `it comes back when the budget had time again and runs out another day`() = runTest {
        val f = Fixture(this)
        val today = f.service()
        val chat = f.chat()
        f.send(chat)
        f.runner.dismissMessages(chat)
        f.finish()
        // Nothing runs, so the service is gone; the day's use leaves the 24-hour window meanwhile.
        today.cancel()
        advanceTimeBy(26.hours)

        f.service()
        f.send(chat, "The next day")
        assertNull(f.note(chat), "there is time left")
        advanceTimeBy(30.minutes)
        f.budget.record(WakeLockBudget.DAILY_BUDGET_MS)
        advanceTimeBy(5.minutes)
        runCurrent()
        assertEquals(true, f.state(chat).running)
        assertEquals(RunNote.WakeBudgetSpent(), f.note(chat))
        f.finish()
    }

    @Test
    fun `the minutes that trickle back as the day passes don't bring it back`() = runTest {
        val f = Fixture(this)
        val today = f.service()
        val chat = f.chat()
        f.send(chat)
        f.runner.dismissMessages(chat)
        f.finish()
        today.cancel()
        // Five minutes of the 90 are free: the lock is armed for them, which isn't "time again".
        advanceTimeBy(24.hours - 85.minutes)
        f.service()
        f.send(chat, "Early the next day")
        // A scheduled job takes them, so the budget is spent once more during the run.
        f.budget.record(30.minutes.inWholeMilliseconds)
        repeat(10) {
            advanceTimeBy(2.minutes)
            runCurrent()
            assertEquals(0, f.budget.remainingMs())
            assertNull(f.note(chat))
        }
        f.finish()
    }

    @Test
    fun `closing the chat's messages before the note came doesn't keep it away`() = runTest {
        val f = Fixture(this)
        val chat = f.chat()
        f.send(chat)
        // No service yet, so the note isn't there: closing here is about whatever else the chat shows.
        f.runner.dismissMessages(chat)
        f.service()
        runCurrent()
        assertEquals(RunNote.WakeBudgetSpent(), f.note(chat))
        f.finish()
    }

    private companion object {
        const val START = 1_798_000_000_000L
    }
}
