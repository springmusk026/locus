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
 * A message sent while the agent works, stopped at every write from the moment it is sent: its own file (which waits
 * for it until it is in the chat), and the run's writes after it. It is never lost once its file is written, never in the
 * chat twice, and stays after the message before it (docs/TESTING.md, "Stopped at every step").
 */
class QueuedMessageStoppedAtEveryStepTest {
    @Test
    fun `sent in the middle of a run, it joins the task once`() {
        everyStep(expected = QUEUE_STEPS + "workspace file three.md") { steps -> attempt(steps, whenAskedFor = "call_2", restarting = true) }
    }

    @Test
    fun `sent while the run's last reply comes in, it starts the next turn once`() {
        everyStep(expected = QUEUE_STEPS) { steps -> attempt(steps, whenAskedFor = "call_3", restarting = true) }
    }

    @Test
    fun `when its file is saved late, behind the database, it is still there once`() {
        everyStep(expected = QUEUE_STEPS) { steps ->
            steps.lateFiles = true
            attempt(steps, whenAskedFor = "call_3", restarting = true)
        }
    }

    @Test
    fun `without a restart it can still be sent after the stop`() {
        everyStep(expected = QUEUE_STEPS, ways = Stop.entries - Stop.KILLED) { steps -> attempt(steps, whenAskedFor = "call_3", restarting = false) }
    }

    /** The message is sent as the model is asked for the reply after [whenAskedFor]'s result. */
    private fun attempt(steps: Steps, whenAskedFor: String, restarting: Boolean) = runTest(timeout = StoppedRuns.HANGS) {
        StoppedRuns(this, steps).use { app ->
            val chat = app.inApp { app.now.graph.conversations.create(ScriptedProvider.config.id).id }
            app.settle()
            steps.onCancel = { app.runner.cancel(chat) }
            app.onRequest = { asked ->
                if (whenAskedFor in asked) {
                    app.onRequest = {}
                    steps.arm()
                    app.runner.send(chat, ALSO)
                }
            }
            app.runner.send(chat, ASK)
            app.settle()
            if (steps.alive) app.checkChat(chat, BOTH, steps)
            if (restarting) app.restart()

            val waiting = app.state(chat).queued.isNotEmpty()
            val lost = !waiting && app.history(chat).none { it.userText == ALSO }
            if (lost) {
                // Only before anything of it was on the disk. A file saved late loses it with the process: nothing else can keep it.
                assertEquals(Stop.KILLED, steps.how)
                assertFalse(SAVED in steps.taken.dropLast(1), "its file was written")
            }
            val sent = if (lost) listOf(ASK) else BOTH
            app.checkChat(chat, sent, steps)
            if (waiting || app.history(chat).last().text != StoppedRuns.DONE) app.runner.resume(chat)
            app.settle()
            app.checkChat(chat, sent, steps)
            assertEquals(StoppedRuns.DONE, app.history(chat).last().text)
            assertTrue(app.state(chat).queued.isEmpty(), "still waiting: ${app.state(chat).queued}")
            // Its file is only removed again by the next start when that failed; the start drops what the chat has.
            val leftBehind = !restarting && steps.how == Stop.FAILED && steps.stopped == SAVED
            if (!leftBehind) assertEquals(emptyList(), File(app.now.graph.context.noBackupFilesDir, "queued").list().orEmpty().toList(), "a sent message is still saved as waiting")
            app.checkWrites()
        }
    }

    private companion object {
        const val ASK = "write the three notes"
        const val ALSO = "and tell me when it's done"
        val BOTH = listOf(ASK, ALSO)
        const val SAVED = "queued messages file"
        val QUEUE_STEPS = setOf(SAVED, "MessageDao.insertAsLeafIfChat", "TaskRunDao.finish")
    }
}
