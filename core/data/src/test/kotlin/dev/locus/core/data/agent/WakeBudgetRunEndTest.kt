package dev.locus.core.data.agent

import dev.locus.core.model.AgentControlTools
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Role
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The wake-budget notice belongs to chats that are running (#711): a run that ends takes it off its chat, so the
 * plan's done notice and the chat's own end-of-run banners show, while the chats still running keep it.
 */
class WakeBudgetRunEndTest {
    private val other = ScriptedProvider.config.copy(id = "other", name = "Other", model = "other-model")
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config, other), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    /** One scripted reply; with [hold], it waits until completed. */
    private class Reply(val body: String, val hold: CompletableDeferred<Unit>? = null) {
        val asked = CompletableDeferred<Unit>()
    }

    private fun TestGraph.replies(vararg replies: Reply) {
        val queue = ArrayDeque(replies.toList())
        http = { request ->
            if (request.url.host == "llm.test") {
                val next = synchronized(queue) { queue.removeFirstOrNull() } ?: error("No scripted reply left")
                next.asked.complete(Unit)
                next.hold?.await()
                respond(next.body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
    }

    private fun TestScope.graph() = TestGraph(backgroundScope, settings)

    private suspend fun TestGraph.ended(chat: String, stillRunning: Int = 0) {
        runner.states.first { it[chat]?.running != true }
        while (runner.activeCount > stillRunning) delay(5)
    }

    private fun TestGraph.state(chat: String) = runner.states.value.getValue(chat)

    @Test
    fun `a plan run that ends while the budget is spent says it ran, without the wake notice`() = runTest {
        val g = graph()
        val running = Reply(ScriptedProvider.text("Renamed everything."), hold = CompletableDeferred())
        g.replies(Reply(ScriptedProvider.toolCall("p1", AgentControlTools.PLAN_PROPOSE, """{"title":"Tidy","steps":["Rename them"]}""")), running)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.conversations.setPlanMode(chat, true)
        g.runner.send(chat, "Tidy my files")
        g.conversations.observeMessages(chat).first { m -> m.any { it.role == Role.TOOL } }
        g.ended(chat)

        g.runner.approvePlan(chat, ModelRef(other.id, other.model))
        running.asked.await()
        g.runner.noteWakeBudgetSpent()
        assertEquals(RunNote.WakeBudgetSpent(), g.state(chat).noticeNote)
        running.hold!!.complete(Unit)
        g.conversations.observeMessages(chat).first { m -> m.lastOrNull()?.text == "Renamed everything." }
        g.ended(chat)

        assertEquals(RunNote.PlanRunDone("other-model (Other)", "test-model (Scripted)"), g.state(chat).noticeNote)
    }

    @Test
    fun `a chat whose run ends loses the wake notice while another chat still runs with it`() = runTest {
        val g = graph()
        val first = Reply(ScriptedProvider.text("A done."), hold = CompletableDeferred())
        val second = Reply(ScriptedProvider.text("B done."), hold = CompletableDeferred())
        g.replies(first, second)
        val a = g.conversations.create(ScriptedProvider.config.id).id
        val b = g.conversations.create(ScriptedProvider.config.id).id
        g.runner.send(a, "Do A")
        first.asked.await()
        g.runner.send(b, "Do B")
        second.asked.await()
        g.runner.noteWakeBudgetSpent()
        assertEquals(RunNote.WakeBudgetSpent(), g.state(a).noticeNote)
        assertEquals(RunNote.WakeBudgetSpent(), g.state(b).noticeNote)

        first.hold!!.complete(Unit)
        g.conversations.observeMessages(a).first { m -> m.lastOrNull()?.text == "A done." }
        g.ended(a, stillRunning = 1)
        // The chat's end-of-run banners (Run again) show only when it has no notice.
        assertNull(g.state(a).notice)
        // AgentService notes the spent budget again on every state change: the ended chat stays without it.
        g.runner.noteWakeBudgetSpent()
        assertNull(g.state(a).notice)
        assertEquals(RunNote.WakeBudgetSpent(), g.state(b).noticeNote)

        second.hold!!.complete(Unit)
        g.ended(b)
    }
}
