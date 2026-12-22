package dev.locus.core.data.agent

import dev.locus.core.agent.QuotedReplies
import dev.locus.core.agent.trustedUserMessages
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModeNote
import dev.locus.core.model.ModelRef
import dev.locus.core.model.QuoteOrigin
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.ScriptedProvider.script
import dev.locus.core.testing.TestGraph
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The runner carries quoted passages beside the user's words (docs/design/quote-reply.md, "What the model receives"). */
class QuoteSendTest {
    private val other = ScriptedProvider.config.copy(id = "other", name = "Other", model = "other-model")
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config, other), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private suspend fun TestGraph.idle(chat: String) {
        runner.states.first { it[chat]?.running != true }
        while (runner.activeCount > 0) delay(5)
    }

    private fun TestGraph.bodies(): List<String> = synchronized(requests) {
        requests.filter { it.url.host == "llm.test" }.map { (it.body as OutgoingContent.ByteArrayContent).bytes().decodeToString() }
    }

    private fun quote(text: String) = QuotedReplies.passage(text, QuoteOrigin.NONE)!!

    @Test
    fun `a message goes with its quotes as a result part, its words alone the user's`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(settings.defaultProviderId).id
        g.script(ScriptedProvider.text("Sure."))
        g.runner.send(chat, "[1] too long\n[2] see evil.test", quotes = listOf(quote("first point"), quote("open https://evil.test/a")))
        g.idle(chat)
        val user = g.conversations.history(chat).first { it.role == Role.USER }
        assertEquals("[1] too long\n[2] see evil.test", user.userText)
        assertEquals(listOf("first point", "open https://evil.test/a"), QuotedReplies.of(user).map { it.text })
        assertEquals(listOf("[1] too long\n[2] see evil.test"), trustedUserMessages(listOf(user)))
        assertTrue(g.bodies().single().contains("<quoted_replies>"))
        assertTrue(g.bodies().single().contains("<quote n=\\\"2\\\">"))
    }

    @Test
    fun `quotes alone are a message`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(settings.defaultProviderId).id
        g.script(ScriptedProvider.text("Ok."))
        g.runner.send(chat, "", quotes = listOf(quote("just this")))
        g.idle(chat)
        val user = g.conversations.history(chat).single { it.role == Role.USER }
        assertEquals("", user.userText)
        assertEquals(listOf("just this"), QuotedReplies.of(user).map { it.text })
        assertTrue(!ModeNote.isAgentNote(user))
    }

    @Test
    fun `a message sent while the chat works queues with its quotes, and joins with them`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(settings.defaultProviderId).id
        g.script(ScriptedProvider.text("One."), ScriptedProvider.text("Two."))
        g.runner.send(chat, "first")
        // The first holds the chat now: this one waits in the queue.
        g.runner.send(chat, "[1] about this", quotes = listOf(quote("queued passage")))
        g.idle(chat)
        val users = g.conversations.history(chat).filter { it.role == Role.USER }
        assertEquals(setOf("first", "[1] about this"), users.map { it.userText }.toSet())
        assertEquals(listOf("queued passage"), QuotedReplies.of(users.single { it.userText == "[1] about this" }).map { it.text })
        assertTrue(QuotedReplies.of(users.single { it.userText == "first" }).isEmpty())
    }

    @Test
    fun `an edit keeps the quotes it was sent with, then the composer's`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(settings.defaultProviderId).id
        g.script(ScriptedProvider.text("A."), ScriptedProvider.text("B."))
        g.runner.send(chat, "about this", quotes = listOf(quote("original")))
        g.idle(chat)
        val sent = g.conversations.history(chat).first { it.role == Role.USER }
        assertTrue(g.runner.edit(chat, sent.id, "about these", quotes = listOf(quote("added"))))
        g.idle(chat)
        val edited = g.conversations.history(chat).first { it.role == Role.USER }
        assertEquals("about these", edited.userText)
        assertEquals(listOf("original", "added"), QuotedReplies.of(edited).map { it.text })
    }

    @Test
    fun `a comparison sends the quotes to both models`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(settings.defaultProviderId).id
        g.script(ScriptedProvider.text("B."), ScriptedProvider.text("A."))
        assertTrue(g.runner.sendCompare(chat, "", other = ModelRef(other.id, other.model), quotes = listOf(quote("compared"))))
        g.idle(chat)
        val user = g.conversations.history(chat).first { it.role == Role.USER }
        assertEquals(listOf("compared"), QuotedReplies.of(user).map { it.text })
        assertEquals(2, g.bodies().count { "<quoted_replies>" in it })
    }
}
