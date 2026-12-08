package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.TodoItem
import dev.locus.core.model.TodoStatus
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The run's checklist reaches its state ([RunState.todos]) once a `todo_write` call has run: the Live Update draws it. */
class RunChecklistTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    @Test
    fun `a checklist the agent wrote is the run's plan, and a new run starts without one`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val todos = """{"todos":[{"content":"Read the notes","status":"completed"},{"content":"Draft the reply","status":"completed","activeForm":"Drafting the reply"}]}"""
        g.script(ScriptedProvider.toolCall("c1", "todo_write", todos), ScriptedProvider.text("Drafted."), ScriptedProvider.text("Hello."))
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "answer the email")
        // Every item done, so the turn ends without a reminder about unfinished ones.
        val done = runner.states.first { it[chat]?.running == false && g.conversations.history(chat).last().text == "Drafted." }.getValue(chat)
        assertEquals(
            listOf(
                TodoItem("Read the notes", TodoStatus.COMPLETED),
                TodoItem("Draft the reply", TodoStatus.COMPLETED, "Drafting the reply"),
            ),
            done.todos,
        )

        // The next turn wrote none: its run started without the last one's.
        runner.send(chat, "thanks")
        val next = runner.states.first { it[chat]?.running == false && g.conversations.history(chat).last().text == "Hello." }.getValue(chat)
        assertNull(next.todos)
    }
}
