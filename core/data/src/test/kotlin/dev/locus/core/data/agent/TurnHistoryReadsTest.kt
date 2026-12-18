package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

/**
 * A turn reads its chat's transcript once: the workflow plan, the reviewer's trusted messages and the model's
 * context all come from that read. Before, each read the whole tree again (two reads a turn, three with the reviewer).
 */
class TurnHistoryReadsTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    @Test
    fun `a turn in a long chat reads its tree once`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        g.script(ScriptedProvider.text("Sure."))
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        repeat(20) { i ->
            g.conversations.appendUserMessage(chat, "question $i")
            g.conversations.append(Message("r$i", chat, Role.ASSISTANT, listOf(Part.Text("answer $i")), 1_000L + i))
        }
        val runner = g.runner
        runCurrent()
        val before = g.database.treeRowReads

        runner.send(chat, "one more")
        runCurrent()
        runner.states.first { it[chat]?.running != true }
        while (runner.activeCount > 0) delay(5)
        runCurrent()

        val reads = g.database.treeRowReads - before
        assertEquals("Sure.", g.conversations.history(chat).last().text)
        // The send's compaction check (40 rows, before the question), the turn itself (41: the earlier messages and
        // the question, once), and after it the title job and the finished notification (42 each). Before, the
        // turn read its 41 twice (the workflow plan, then the model's context): 206.
        assertEquals(40 + 41 + 42 + 42, reads)
    }
}
