package dev.locus.core.data.tasks

import android.app.Application
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.MINUTE
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.TASK
import dev.locus.core.model.TaskConditions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A daily run handing off to its next one while the user edits, pauses or deletes the task, or a restore stops every
 * schedule: one side holds the task's lock and the other waits for it, whichever comes first, so the user's change is
 * never undone and exactly one run waits (or none, once the task is off) (docs/design/scheduled-runs.md).
 */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class TaskLockTest {
    private val context = RuntimeEnvironment.getApplication()

    /** A daily task at 08:00 whose run due at [DUE] is going (its work [Daily.work]), and a gate to hold one side at. */
    private class Daily(val f: TaskWorkerFixture, val work: UUID) {
        val parked = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()

        /** Parks the first of the hand-offs and edits to reach [hold] there until [gate] opens. */
        suspend fun hold() {
            if (parked.complete(Unit)) gate.await()
        }

        fun planned() = TaskTimes(f.context).planned(TASK)
    }

    private suspend fun TestScope.daily(): Daily {
        val f = TaskWorkerFixture(this, context)
        f.clock = { NOW.toEpochMilli() }
        f.zone = ZoneOffset.UTC
        f.task(interval = TaskTiming.DAY_MINUTES)
        return Daily(f, f.enqueuedDaily(DUE.toEpochMilli(), NOW.toEpochMilli()).second)
    }

    private fun TestScope.handOff(d: Daily) = async { d.f.tasks.handOff(TASK, d.work, MINUTE, DUE.toEpochMilli()) }

    private fun TestScope.edit(d: Daily) = async {
        d.f.tasks.update(TASK, "Morning plan", "Write my plan", TaskTiming.DAY_MINUTES, TaskConditions(), timeOfDay = NINE)
    }

    /** Starts [first] and parks it inside the lock, then [second], and shows [second] waits; then lets both finish. */
    private suspend fun TestScope.race(d: Daily, first: Deferred<*>, second: () -> Deferred<*>, whileWaiting: suspend () -> Unit) {
        val other = try {
            // Not runCurrent: WorkManager answers on a thread of its own, which the test's clock doesn't wait for.
            withContext(Dispatchers.Default) { withTimeout(LIMIT) { d.parked.await() } }
            val waiting = second()
            runCurrent()
            assertFalse(waiting.isCompleted, "the other side waits for the lock")
            whileWaiting()
            waiting
        } finally {
            // Also when a check fails: the hand-off is parked where a cancel can't reach it, and the test would hang.
            d.gate.complete(Unit)
        }
        first.await()
        other.await()
    }

    @Test
    fun `an edit, then the hand-off, keeps the new time with one run waiting`() = runTest {
        val d = daily()
        d.f.tasks.whileLocked = { d.hold() }
        race(d, edit(d), { handOff(d) }) {
            assertEquals(DUE.toEpochMilli(), d.planned(), "the hand-off didn't get in before the edit's writes")
        }
        assertNineTomorrowOrToday(d)
    }

    @Test
    fun `the hand-off, then an edit, keeps the new time with one run waiting`() = runTest {
        val d = daily()
        // Held after it recorded tomorrow's 08:00 and before it enqueued it.
        d.f.work.keeper.afterSlot = { d.hold() }
        race(d, handOff(d), { edit(d) }) {
            assertEquals(NEXT.toEpochMilli(), d.planned(), "the edit didn't get in between the hand-off's two writes")
        }
        assertNineTomorrowOrToday(d)
    }

    @Test
    fun `a pause, then the hand-off, leaves nothing waiting`() = runTest {
        val first = daily()
        first.f.tasks.whileLocked = { first.hold() }
        race(first, async { first.f.tasks.setEnabled(TASK, false) }, { handOff(first) }) {}
        assertEquals(emptyList(), first.f.waiting())
    }

    @Test
    fun `the hand-off, then a pause, leaves nothing waiting`() = runTest {
        val d = daily()
        d.f.work.keeper.afterSlot = { d.hold() }
        race(d, handOff(d), { async { d.f.tasks.setEnabled(TASK, false) } }) {
            assertTrue(d.f.graph.database.scheduledTaskDao.get(TASK)!!.enabled, "the pause waits")
        }
        assertEquals(emptyList(), d.f.waiting())
    }

    @Test
    fun `a delete and the hand-off in either order leave nothing waiting`() = runTest {
        val first = daily()
        first.f.tasks.whileLocked = { first.hold() }
        race(first, async { first.f.tasks.delete(TASK) }, { handOff(first) }) {}
        assertEquals(emptyList(), first.f.waiting())

        val second = daily()
        second.f.work.keeper.afterSlot = { second.hold() }
        race(second, handOff(second), { async { second.f.tasks.delete(TASK) } }) {
            assertTrue(second.f.graph.database.scheduledTaskDao.get(TASK) != null, "the delete waits")
        }
        assertEquals(emptyList(), second.f.waiting())
    }

    @Test
    fun `the hand-off, then a restore's cancel, leaves nothing waiting`() = runTest {
        val d = daily()
        d.f.work.keeper.afterSlot = { d.hold() }
        race(d, handOff(d), { async { d.f.tasks.cancelAllScheduled() } }) {}
        assertEquals(emptyList(), d.f.waiting())
    }

    @Test
    fun `after a restore's cancel the hand-off finds its own work cancelled and enqueues nothing, and the reschedule sets one up`() = runTest {
        val d = daily()
        d.f.tasks.cancelAllScheduled()
        d.f.tasks.handOff(TASK, d.work, MINUTE, DUE.toEpochMilli())
        assertEquals(emptyList(), d.f.waiting())

        d.f.tasks.rescheduleAll()
        assertEquals(NEXT.toEpochMilli() - NOW.toEpochMilli(), d.f.waiting().single().initialDelayMillis)
    }

    /** The user's 09:00, from its next occurrence (today, since it's 08:00), is the slot and the one run waiting. */
    private fun assertNineTomorrowOrToday(d: Daily) {
        val nine = TaskTiming.first(NINE, NOW, ZoneOffset.UTC).toEpochMilli()
        assertEquals(NINE, TaskTimes(context).timeOfDay(TASK))
        assertEquals(nine, d.planned())
        assertEquals(nine - NOW.toEpochMilli(), d.f.waiting().single().initialDelayMillis)
    }

    private companion object {
        val NOW: Instant = Instant.parse("2026-03-10T08:00:30Z")
        val DUE: Instant = Instant.parse("2026-03-10T08:00:00Z")
        val NEXT: Instant = Instant.parse("2026-03-11T08:00:00Z")
        const val NINE = 9 * 60
        const val LIMIT = 10_000L
    }
}
