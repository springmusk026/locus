package dev.locus.core.data.agent

import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.Steps
import dev.locus.core.testing.Stop
import dev.locus.core.testing.everyStep
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * An agent run with three tool calls (two in one reply, then one), stopped at every write it makes: the database's, and
 * the workspace files its tools write (docs/TESTING.md, "Stopped at every step"). After any stop the user's message is
 * there once, every call is answered once and truthfully (never "not run" when it ran), nothing ran twice, the chat isn't
 * shown running, and going on finishes the task. Then nothing is left of a reply that was only half-written.
 */
class RunStoppedAtEveryStepTest {
    @Test
    fun `stopped anywhere, then started again, the task can be continued and does nothing twice`() {
        everyStep(expected = RUN_STEPS) { steps ->
            attempt(steps) { chat ->
                restart()
                goOn(chat, steps)
            }
        }
    }

    @Test
    fun `stopped anywhere while the app lives on, the task can be continued without a restart`() {
        everyStep(expected = RUN_STEPS, ways = Stop.entries - Stop.KILLED) { steps -> attempt(steps) { chat -> goOn(chat, steps) } }
    }

    @Test
    fun `killed again anywhere while the app starts after a kill, the chat is still repaired once`() {
        // The first process dies with two calls answered in neither the chat nor, for the second, the audit log.
        val firstDeath = 9
        val repairs = setOf("TaskRunDao.finish", "MessageDao.insertAsLeafIfChat")
        everyStep(expected = repairs) { second ->
            attempt(Steps(firstDeath, Stop.KILLED)) { chat ->
                second.onCancel = { runner.cancel(chat) }
                restart(second)
                restart()
                assertTrue(state(chat).interrupted, "Continue isn't offered")
                goOn(chat, second)
            }
        }
    }

    /** Runs the task until [steps] stop it, checks the chat if the process lives, and hands over to [then]. */
    private fun attempt(steps: Steps, then: suspend StoppedRuns.(chat: String) -> Unit) = runTest(timeout = StoppedRuns.HANGS) {
        StoppedRuns(this, steps).use { app ->
            val chat = app.inApp { app.now.graph.conversations.create(ScriptedProvider.config.id).id }
            app.settle()
            steps.onCancel = { app.runner.cancel(chat) }
            steps.arm()
            app.runner.send(chat, ASK)
            app.settle()
            if (steps.alive) app.checkChat(chat, listOf(ASK), steps)
            app.then(chat)
        }
    }

    /** What the user does next: Continue, or sends the message again if the process died before it was stored. */
    private suspend fun StoppedRuns.goOn(chat: String, steps: Steps) {
        val lost = history(chat).isEmpty()
        if (lost) {
            assertEquals(Stop.KILLED, steps.how, "only a killed process may lose what was just sent")
            assertFalse("MessageDao.insertAsLeafIfChat" in steps.taken.dropLast(1), "it was stored, and is gone")
        }
        checkChat(chat, if (lost) emptyList() else listOf(ASK), steps)
        val unfinished = history(chat).lastOrNull()?.text != StoppedRuns.DONE
        if (unfinished && !lost && steps.how == Stop.KILLED) assertTrue(state(chat).interrupted, "Continue isn't offered")
        if (lost) runner.send(chat, ASK) else if (unfinished) runner.resume(chat)
        settle()
        checkChat(chat, listOf(ASK), steps)
        assertEquals(StoppedRuns.DONE, history(chat).last().text)
        assertFalse(state(chat).interrupted, "Continue is offered for a finished task")
        assertEquals(null, state(chat).error)
        assertEquals(null, state(chat).half)
        assertEquals(emptyList(), File(now.graph.context.noBackupFilesDir, HalfReplies.DIR).list().orEmpty().toList())
        checkWrites()
    }

    private companion object {
        const val ASK = "write the three notes"
        val RUN_STEPS = setOf(
            "TaskRunDao.insert", "MessageDao.insertAsLeafIfChat", "workspace file one.md", "workspace file two.md", "workspace file three.md",
            "FileChangeDao.insert", "AuditDao.insert", "TaskRunDao.finish",
        )
    }
}
