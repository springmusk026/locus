package dev.locus.core.data.tasks

import android.app.Application
import android.app.Notification
import androidx.work.workDataOf
import dev.locus.core.data.lock.LockedNotifications
import dev.locus.core.data.tasks.TaskWorkerFixture.Companion.TASK
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.inRealTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.ConscryptMode
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a task's result notification shows: nothing when the run proposed, and never a locked chat's text. */
@RunWith(RobolectricTestRunner::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [36], application = Application::class)
class TaskWorkerNotificationTest {
    private val context = RuntimeEnvironment.getApplication()
    private val input = workDataOf(TaskWorker.KEY_TASK_ID to TASK)

    private fun Notification.texts() = listOfNotNull(
        extras.getCharSequence(Notification.EXTRA_TEXT),
        extras.getCharSequence(Notification.EXTRA_BIG_TEXT),
    ).map { it.toString() }

    @Test
    fun `a run that proposed posts no result of its own, only Needs you's`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        // Stamped after the worker starts, so the proposal counts as this run's.
        f.graph.proposalClock = System.currentTimeMillis() + 60_000
        f.graph.script(
            ScriptedProvider.toolCall("call-1", "write_file", """{"path":"notes/plan.md","content":"Buy milk"}"""),
            ScriptedProvider.text("I proposed writing notes/plan.md."),
        )

        inRealTime { f.worker(input).doWork() }

        assertEquals(1, f.graph.database.proposalRows.size)
        assertTrue(f.results().isEmpty(), f.results().map { it.texts() }.toString())
    }

    @Test
    fun `a run that didn't propose posts its result`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        f.graph.script(ScriptedProvider.text("Plan: buy milk."))
        f.worker(input).doWork()
        assertTrue(f.results().single().texts().any { "Plan: buy milk." in it })
    }

    @Test
    fun `a locked chat's result shows the locked text, never the real one`() = runTest {
        val f = TaskWorkerFixture(this, context)
        val chat = f.graph.conversations.create(ScriptedProvider.config.id).id
        val workId = UUID.randomUUID()
        // A retry of work whose run had sent its prompt in this chat: it closes the run and says so.
        f.task(interval = 60, workId = workId.toString(), chat = chat)
        // The lock's status has loaded, and the chat is locked with no yield before the run: the status is a step behind.
        f.lock.loaded()
        f.lock.setChatLocked(chat, true)

        f.worker(input, id = workId).doWork()

        val summary = f.graph.database.scheduledTaskDao.get(TASK)!!.lastSummary!!
        val texts = f.results().single().texts()
        assertEquals(listOf(LockedNotifications.lockedChatText(context)), texts.distinct())
        assertFalse(texts.any { summary in it })
    }

    @Test
    fun `locking a chat takes its result down when a newer run is the task's latest, and when the task is deleted`() = runTest {
        val f = TaskWorkerFixture(this, context)
        val notices = AndroidTaskResultNotices(context)
        f.task(interval = 60)
        f.graph.script(ScriptedProvider.text("Plan: buy milk."))
        f.worker(input).doWork()
        val chat = f.graph.database.scheduledTaskDao.get(TASK)!!.lastConversationId!!
        // A later run that posted nothing, then the task itself is gone: its row names another chat, then none.
        f.tasks.recordRun(TASK, "a-newer-chat", "Nothing new.")
        f.tasks.delete(TASK)

        notices.clearChat("another-chat")
        assertEquals(1, f.results().size, "another chat's lock leaves it")
        notices.clearChat(chat)
        assertTrue(f.results().isEmpty())
    }

    @Test
    fun `a result without words says to tap, not nothing`() {
        assertEquals("Tap to see the result.", ResultNotifications.resultText(context, "![](chart.png)"))
        assertEquals("Done.", ResultNotifications.resultText(context, "**Done.**"))
    }

    @Test
    fun `code in a result stays as written`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        f.graph.script(ScriptedProvider.text("**Changed** `__init__.py` to List<Foo>."))
        f.worker(input).doWork()
        val texts = f.results().single().texts()
        assertTrue(texts.any { "Changed __init__.py to List<Foo>." in it }, texts.toString())
    }

    /** Answers the run's request with [then], once the chat it runs in is locked. */
    private fun TaskWorkerFixture.lockWhileItRuns(then: suspend () -> Unit = {}) {
        val answer = graph.http
        graph.http = { request ->
            lock.setChatLocked(graph.database.scheduledTaskDao.get(TASK)!!.runConversationId!!, true)
            then()
            answer(request)
        }
    }

    @Test
    fun `a chat locked while its run goes on shows the locked text`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        f.graph.script(ScriptedProvider.text("Plan: buy milk."))
        f.lockWhileItRuns()
        f.worker(input).doWork()
        val notice = f.results().single()
        assertEquals(listOf(LockedNotifications.lockedChatText(context)), notice.texts().distinct())
        assertEquals(context.getColor(dev.locus.core.data.R.color.data_notice_locus), notice.color, "nor does its colour say how it ended")
    }

    @Test
    fun `a stopped run still says so, with the lock as it is then`() = runTest {
        val f = TaskWorkerFixture(this, context)
        f.task(interval = 60)
        val asked = CompletableDeferred<Unit>()
        f.lockWhileItRuns { asked.complete(Unit); awaitCancellation() }
        val run = launch { f.worker(input).doWork() }
        asked.await()
        run.cancelAndJoin()
        assertEquals(listOf(LockedNotifications.lockedChatText(context)), f.results().single().texts().distinct())
    }
}
