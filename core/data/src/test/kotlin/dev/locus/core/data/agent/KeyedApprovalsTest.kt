package dev.locus.core.data.agent

import dev.locus.core.agent.ApprovalKeys
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Role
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
 * Two chats waiting on calls with the same id (#521): a server that numbers its calls, or none, gives every chat a
 * `call_1`. An answer names its chat and call, so it reaches only the card it was given for.
 */
class KeyedApprovalsTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private fun write(file: String) = ScriptedProvider.toolCall("k1", "write_file", """{"path":"$file","content":"hello"}""")

    private fun TestScope.graph() = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))

    /** Sends a message whose write_file nobody answers, until the run has parked. */
    private suspend fun TestScope.parked(g: TestGraph): String {
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        runCurrent()
        g.runner.send(chat, "save a note")
        g.runner.states.first { it[chat]?.parked != null && it[chat]?.running == false }
        runCurrent()
        return chat
    }

    @Test
    fun `an approval reaches only its own chat when two chats wait on the same call id`() = runTest {
        val g = graph()
        g.script(write("a.md"), write("b.md"), ScriptedProvider.text("Saved."))
        val a = parked(g)
        val b = parked(g)
        assertEquals(listOf("k1", "k1"), g.runner.pendingApprovals.map { it.callId })

        g.runner.answer(ApprovalKeys.of(a, "k1"), true)
        g.runner.states.first { it[a]?.running == false && it[a]?.parked == null }
        runCurrent()

        assertTrue(File(g.workspace.base, "a.md").exists())
        assertFalse(File(g.workspace.base, "b.md").exists())
        assertEquals(Role.TOOL, g.conversations.history(a).first { it.role == Role.TOOL }.role)
        // B still waits on its own card, untouched.
        assertEquals(listOf(ApprovalKeys.of(b, "k1")), g.runner.pendingApprovals.map { it.key })
        assertEquals(Role.ASSISTANT, g.conversations.history(b).last().role)
    }

    @Test
    fun `a bare call id from an older notification answers nothing when two cards share it`() = runTest {
        val g = graph()
        g.script(write("a.md"), write("b.md"))
        val a = parked(g)
        val b = parked(g)

        g.runner.answer("k1", true)
        runCurrent()

        assertFalse(File(g.workspace.base, "a.md").exists())
        assertFalse(File(g.workspace.base, "b.md").exists())
        assertEquals(setOf(ApprovalKeys.of(a, "k1"), ApprovalKeys.of(b, "k1")), g.runner.pendingApprovals.map { it.key }.toSet())
    }
}
