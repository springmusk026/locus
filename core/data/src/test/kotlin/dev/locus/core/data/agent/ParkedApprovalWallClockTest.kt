package dev.locus.core.data.agent

import dev.locus.core.agent.ParkedApprovals
import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A parked approval's timer stops while the phone sleeps, so an answer counts only while the wall clock is before
 * the card's expiry, even when the timer hasn't fired yet (docs/design/approvals-waiting.md, "Parked approvals").
 */
class ParkedApprovalWallClockTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private val write = ScriptedProvider.toolCall("k1", "write_file", """{"path":"notes.md","content":"hello"}""")

    private fun TestGraph.written(): File = File(workspace.base, "notes.md")

    /** A chat whose write_file is parked unanswered; returns it and the card's expiry. */
    private suspend fun TestScope.parked(g: TestGraph): Pair<String, Long> {
        g.script(write, ScriptedProvider.text("Saved."))
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        runCurrent()
        g.runner.send(chat, "save a note")
        val state = g.runner.states.first { it[chat]?.parked != null && it[chat]?.running == false }
        runCurrent()
        return chat to state.getValue(chat).parked!!.expiresAt
    }

    @Test
    fun `an answer after the wall-clock expiry is refused though the timer hasn't fired`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val (chat, expiresAt) = parked(g)
        // The phone slept past the expiry: virtual time (the timer) barely moved.
        g.runner.wallClock = { expiresAt }

        g.runner.answer("k1", true)
        g.runner.states.first { it[chat]?.parked?.expired == true }
        runCurrent()

        assertFalse(g.written().exists())
        assertEquals(ParkedApprovals.EXPIRED, g.conversations.history(chat).last().toolResults.single().content)
        assertTrue(g.runner.pendingApprovals.isEmpty())
    }

    @Test
    fun `an answer just before the wall-clock expiry runs the call`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val (chat, expiresAt) = parked(g)
        g.runner.wallClock = { expiresAt - 1 }

        g.runner.answer("k1", true)
        g.runner.states.first { it[chat]?.running == false && it[chat]?.parked == null }

        assertEquals("hello", g.written().readText())
        assertEquals("Saved.", g.conversations.history(chat).last().text)
    }
}
