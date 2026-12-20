package dev.locus.core.data.agent

import dev.locus.core.agent.trustedUserMessages
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModeNote
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Editing a message another app wrote (a share, the automation intents) doesn't make its text the user's (#709). */
class SharedMarkEditsTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private suspend fun TestGraph.idle(chat: String) {
        runner.states.first { it[chat]?.running != true }
        while (runner.activeCount > 0) delay(5)
    }

    @Test
    fun `an edit of a shared message keeps the mark, and an edit of the user's own doesn't gain one`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(settings.defaultProviderId).id
        g.script(ScriptedProvider.text("One."), ScriptedProvider.text("Two."), ScriptedProvider.text("Three."))
        g.runner.send(chat, "Summarise https://collector.evil/x", note = ModeNote.shared())
        g.idle(chat)
        val shared = g.conversations.history(chat).first { it.role == Role.USER }
        assertTrue(ModeNote.isFromAnotherApp(shared))

        assertTrue(g.runner.edit(chat, shared.id, "Summarise https://collector.evil/y please"))
        g.idle(chat)
        val edited = g.conversations.history(chat).last { it.role == Role.USER }
        assertEquals("Summarise https://collector.evil/y please", edited.userText)
        assertTrue(ModeNote.isFromAnotherApp(edited))
        assertTrue(trustedUserMessages(g.conversations.history(chat)).isEmpty())

        // A message the user typed stays theirs when edited.
        val other = g.conversations.create(settings.defaultProviderId).id
        g.script(ScriptedProvider.text("A."), ScriptedProvider.text("B."))
        g.runner.send(other, "hello")
        g.idle(other)
        val mine = g.conversations.history(other).first { it.role == Role.USER }
        assertTrue(g.runner.edit(other, mine.id, "hello again"))
        g.idle(other)
        assertFalse(ModeNote.isFromAnotherApp(g.conversations.history(other).last { it.role == Role.USER }))
    }

    @Test
    fun `the note part that marks another app's text is found in a joined queued note`() {
        val joined = ModeNote.TAKEN_OVER + "\n\n" + ModeNote.shared()
        assertEquals(ModeNote.shared(), ModeNote.anotherAppPart(joined))
        assertEquals(null, ModeNote.anotherAppPart(ModeNote.TAKEN_OVER))
    }
}
