package dev.locus.core.testing

import dev.locus.core.database.ConversationEntity
import dev.locus.core.database.TaskRunEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The helper itself: a check that stops nothing, or reports the wrong write, would pass whatever the app does. */
class EveryStepTest {
    private val log = mutableListOf<String>()

    @Test
    fun `work that writes nothing fails the check`() {
        val e = assertFailsWith<AssertionError> { everyStep(expected = emptySet()) { it.arm() } }
        assertContains(e.message!!, "Nothing to stop at")
    }

    @Test
    fun `an expected write that never comes fails the check`() {
        val e = assertFailsWith<AssertionError> { everyStep(expected = setOf("a", "gone")) { steps -> twoFiles(steps) } }
        assertContains(e.message!!, "Never stopped at [gone]")
    }

    @Test
    fun `every write is stopped once in every way, then the work runs undisturbed`() {
        val stops = mutableListOf<String>()
        assertEquals(listOf("a", "b"), everyStep(expected = setOf("a", "b")) { steps -> twoFiles(steps); stops += "${steps.how} ${steps.stopped}" })
        assertEquals(Stop.entries.flatMap { listOf("$it a", "$it b", "$it null") }, stops)
    }

    @Test
    fun `a failure names the way, the number and the write, and goes on to the other stops`() {
        val e = assertFailsWith<AssertionError> {
            everyStep(expected = setOf("a"), ways = listOf(Stop.KILLED, Stop.FAILED)) { steps ->
                twoFiles(steps)
                assertEquals(null, steps.stopped.takeIf { it == "b" }, "broken")
            }
        }
        assertContains(e.message!!, "2 stops went wrong")
        assertContains(e.message!!, "KILLED at step 2, b (after a). Again: everyStep(only = Stop.KILLED to 2)")
        assertContains(e.message!!, "FAILED at step 2, b (after a)")
    }

    @Test
    fun `a stop left picked out fails though it passes`() {
        val e = assertFailsWith<AssertionError> { everyStep(expected = emptySet(), only = Stop.KILLED to 1) { steps -> twoFiles(steps) } }
        assertContains(e.message!!, "Take `only` out")
    }

    @Test
    fun `a killed process writes nothing more, not even in a finally`() = runTest {
        assertEquals(listOf("one"), rowsAfter(Steps(2, Stop.KILLED)))
        assertEquals(emptyList(), log)
    }

    @Test
    fun `a stop before the write leaves it out, one after it keeps it, and both run the cleanup`() = runTest {
        assertEquals(listOf("one", "two"), rowsAfter(Steps(2, Stop.CANCELLED_AFTER)))
        assertEquals(listOf("cleanup"), log)
        log.clear()
        // FakeDatabase stores without looking at the caller's cancellation; the write after it isn't reached.
        assertEquals(false, "three" in rowsAfter(Steps(2, Stop.CANCELLED)))
        assertEquals(listOf("cleanup"), log)
    }

    @Test
    fun `a failed write changes nothing and is told to its caller`() = runTest {
        assertEquals(listOf("one"), rowsAfter(Steps(2, Stop.FAILED)))
        assertEquals(listOf("failed: SQLException", "cleanup"), log)
    }

    /** Three rows stored through the wrapped DAOs, stopped by [steps]; the names of those that are there after it. */
    private suspend fun TestScope.rowsAfter(steps: Steps): List<String> {
        val database = FakeDatabase()
        database.conversationDao.upsert(ConversationEntity("chat", "Chat", null, "", 1, 1))
        val dao = steps.watch(database).taskRunDao
        val job = Job()
        steps.onCancel = { job.cancel() }
        steps.arm()
        CoroutineScope(job + StandardTestDispatcher(testScheduler)).launch {
            try {
                listOf("one", "two", "three").forEach {
                    dao.insert(TaskRunEntity(it, "chat", 1))
                    kotlinx.coroutines.yield()
                }
            } catch (e: androidx.sqlite.SQLiteException) {
                log += "failed: ${e::class.simpleName}"
            } finally {
                log += "cleanup"
            }
        }
        testScheduler.advanceUntilIdle()
        return listOf("one", "two", "three").filter { id -> database.taskRunDao.all("chat").any { it.id == id } }
    }

    private fun twoFiles(steps: Steps) {
        steps.arm()
        runCatching {
            steps.file("a") {}
            steps.file("b") {}
        }
        // The work goes on to its end after a stop that leaves the process alive.
        if (steps.alive && "b" !in steps.taken) steps.file("b") {}
    }
}
