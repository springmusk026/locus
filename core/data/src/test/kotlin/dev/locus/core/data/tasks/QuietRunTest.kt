package dev.locus.core.data.tasks

import dev.locus.core.database.ScheduledTaskEntity
import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskNotify
import dev.locus.core.model.TaskRunOutcome
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import dev.locus.core.testing.inRealTime
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A scheduled run of a quiet task records its result without notifying (docs/design/scheduled-runs.md, "Notify"). */
class QuietRunTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private val args = """{"path":"notes/plan.md","content":"Buy milk"}"""

    private class Fixture(val graph: TestGraph, val run: ScheduledRun) {
        val notified = mutableListOf<String>()

        suspend fun task() = graph.database.scheduledTaskDao.get(TASK)!!

        suspend fun go() = inRealTime { run.run(TASK, "w1", runNow = false, stopReason = { 0 }, notify = { _, text, _ -> notified += text }) }

        fun reachedOtherDevices() = graph.requests.any { it.url.host == "ntfy.example" }

        /** The text of the first message of the run's request to the model. */
        fun sentToModel(): String = (graph.requests.first { it.url.host == "llm.test" }.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()
    }

    private suspend fun TestScope.fixture(mode: TaskNotify?, vararg script: String): Fixture {
        val g = TestGraph(backgroundScope, settings)
        val task = ScheduledTaskEntity(TASK, "Weather", "Will it rain?", 60, true, 0, null, null, null)
        g.database.scheduledTaskDao.upsert(if (mode == null) task else task.copy(notifyMode = mode.name))
        g.secrets.put(dev.locus.core.datastore.SecretStore.connectorSecret(dev.locus.core.integrations.Integrations.ntfy.secret), "https://ntfy.example/results_4f9a")
        if (script.isNotEmpty()) g.script(*script)
        val run = ScheduledRun(g.tasks, g.conversations, g.settingsRepository, g.runner, g.secrets, proposals = g.proposals)
        // Before the proposals' own clock, so a proposal made during the run counts as made since it started.
        run.clock = { g.proposalClock - 1 }
        return Fixture(g, run)
    }

    @Test
    fun `no news from a task that notifies on news is recorded quietly and counts as seen`() = runTest {
        val f = fixture(TaskNotify.NEWS, ScriptedProvider.text("Checked the forecast: dry all week.\nNO_NEWS"))
        assertEquals(ScheduledRun.Result.DONE, f.go())
        assertTrue(f.notified.isEmpty())
        assertFalse(f.reachedOtherDevices())
        val task = f.task()
        assertTrue(task.lastNoNews)
        assertEquals("Checked the forecast: dry all week.", task.lastSummary)
        assertEquals(TaskRunOutcome.DONE.name, task.lastOutcome)
        assertNull(task.runWorkId)
        // The result counts as seen, so it isn't an unread result in Needs you.
        assertNotNull(task.lastRunAt)
        assertEquals(task.lastRunAt, task.lastSeenRunAt)
        assertFalse(f.graph.tasks.tasks.first().single().resultUnread)
    }

    @Test
    fun `an answer with news notifies and goes to other devices`() = runTest {
        val f = fixture(TaskNotify.NEWS, ScriptedProvider.text("Rain after 3 pm: take an umbrella."))
        f.go()
        assertEquals(1, f.notified.size)
        assertTrue(f.notified.single().startsWith("Rain after 3 pm: take an umbrella."))
        assertTrue(f.reachedOtherDevices())
        val task = f.task()
        assertFalse(task.lastNoNews)
        assertTrue(task.lastSeenRunAt == null || task.lastSeenRunAt!! < task.lastRunAt!!, "the result is unread")
        // The prompt tells a task set to news about the marker.
        assertTrue(ScheduledRun.NO_NEWS_INSTRUCTION in f.sentToModel().replace("\\n", "\n"))
    }

    @Test
    fun `no news with a proposal in the chat still notifies`() = runTest {
        val f = fixture(
            TaskNotify.NEWS,
            ScriptedProvider.toolCall("call-1", "write_file", args),
            ScriptedProvider.text("I proposed writing notes/plan.md.\nNO_NEWS"),
        )
        f.go()
        assertEquals(1, f.graph.database.proposalRows.size)
        assertEquals(1, f.notified.size)
        assertTrue(f.reachedOtherDevices())
        // The summary is still recorded without the marker.
        assertEquals("I proposed writing notes/plan.md.", f.task().lastSummary)
        // A run that proposed something isn't "No news": it is an unread result.
        assertFalse(f.task().lastNoNews)
        assertTrue(f.graph.tasks.tasks.first().single().resultUnread)
    }

    @Test
    fun `a finished run of an only-proposals-and-failures task is quiet, with or without the marker`() = runTest {
        val f = fixture(TaskNotify.PROBLEMS, ScriptedProvider.text("Rain after 3 pm.\nNO_NEWS"))
        assertEquals(ScheduledRun.Result.DONE, f.go())
        assertTrue(f.notified.isEmpty())
        assertFalse(f.reachedOtherDevices())
        val task = f.task()
        // No marker is asked for or parsed in this mode: the answer is kept as it is, and is an unread result.
        assertFalse(task.lastNoNews)
        assertEquals("Rain after 3 pm.\nNO_NEWS", task.lastSummary)
        assertTrue(task.lastSeenRunAt == null || task.lastSeenRunAt!! < task.lastRunAt!!)
        assertFalse(ScheduledRun.NO_NEWS_INSTRUCTION in f.sentToModel().replace("\\n", "\n"))
    }

    @Test
    fun `a failure notifies even in the quietest mode`() = runTest {
        val f = fixture(TaskNotify.PROBLEMS)
        f.graph.settingsStore.updateData { it.copy(providers = emptyList(), defaultProviderId = null) }
        assertEquals(ScheduledRun.Result.FAILED, f.go())
        assertEquals(1, f.notified.size)
        assertTrue(f.notified.single().startsWith("Failed"))
        assertTrue(f.reachedOtherDevices())
        assertEquals(TaskRunOutcome.FAILED.name, f.task().lastOutcome)
    }

    @Test
    fun `an always-notify task notifies on a no-news answer and its prompt has no marker instruction`() = runTest {
        val f = fixture(TaskNotify.ALWAYS, ScriptedProvider.text("Nothing new.\nNO_NEWS"))
        f.go()
        assertEquals(1, f.notified.size)
        assertTrue(f.reachedOtherDevices())
        assertFalse(f.task().lastNoNews)
        assertEquals("Nothing new.\nNO_NEWS", f.task().lastSummary)
        assertFalse("NO_NEWS" in f.sentToModel().substringBefore("Nothing new"))
        assertFalse(ScheduledRun.NO_NEWS_INSTRUCTION in f.sentToModel().replace("\\n", "\n"))
    }

    @Test
    fun `a task from before, made through the entity's defaults, notifies always`() = runTest {
        val f = fixture(null, ScriptedProvider.text("Nothing new.\nNO_NEWS"))
        assertEquals("ALWAYS", f.task().notifyMode)
        assertEquals(TaskNotify.ALWAYS, f.graph.tasks.tasks.first().single().notify)
        f.go()
        assertEquals(1, f.notified.size)
    }

    @Test
    fun `a new task is quiet on no news and an update changes or keeps its mode`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val id = g.tasks.create("News", "Any news?", 60)
        assertEquals(TaskNotify.NEWS, g.tasks.tasks.first().first { it.id == id }.notify)
        assertTrue(g.tasks.update(id, "News", "Any news?", 60, dev.locus.core.model.TaskConditions(), notify = TaskNotify.PROBLEMS))
        assertEquals("PROBLEMS", g.database.scheduledTaskDao.get(id)!!.notifyMode)
        assertTrue(g.tasks.update(id, "News", "Any news?", 60, dev.locus.core.model.TaskConditions()))
        assertEquals("PROBLEMS", g.database.scheduledTaskDao.get(id)!!.notifyMode)
    }

    @Test
    fun `a quiet run leaves an earlier unread result unread`() = runTest {
        val f = fixture(TaskNotify.NEWS, ScriptedProvider.text("Same as before.\nNO_NEWS"))
        // An earlier run's result the user never opened.
        f.graph.database.scheduledTaskDao.setLastRun(TASK, 10, "old-chat", "Rain!", "DONE", noNews = false)
        f.go()
        // The unread news stays the task's last result; the quiet run's chat is only in the chat list.
        val task = f.task()
        assertEquals("old-chat", task.lastConversationId)
        assertEquals("Rain!", task.lastSummary)
        assertEquals(10L, task.lastRunAt)
        assertFalse(task.lastNoNews)
        assertTrue(f.graph.tasks.tasks.first().single().resultUnread)
        assertNull(task.runWorkId)
    }

    private companion object {
        const val TASK = "weather"
    }
}
