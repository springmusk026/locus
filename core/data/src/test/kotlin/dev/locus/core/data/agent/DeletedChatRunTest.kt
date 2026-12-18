package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.TaskOutcome
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A chat deleted while its run is under way: the run stops there, as if cancelled. No tool call of it runs and no
 * approval is asked for the chat that's gone, whether the run is the user's or a scheduled one.
 */
class DeletedChatRunTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    /** One scripted reply; with [hold], it waits until completed (never, when nobody completes it). */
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

    private fun TestScope.graph(s: AppSettings) = TestGraph(backgroundScope, s, dispatcher = StandardTestDispatcher(testScheduler))

    /** Waits in real time: the stores use their own threads. */
    private suspend fun until(what: String, check: suspend () -> Boolean) {
        withContext(Dispatchers.Default) {
            withTimeout(10_000) { while (!check()) delay(10) }
        }
        assertTrue(check(), what)
    }

    private val writeCall = ScriptedProvider.toolCall("w1", "write_file", """{"path":"gone.md","content":"x"}""")

    @Test
    fun `a reply that comes after its chat was deleted runs none of its calls`() = runTest {
        val g = graph(settings.copy(toolPolicies = mapOf("write_file" to ToolPolicy.ALLOW)))
        val chat = g.conversations.create(settings.defaultProviderId).id
        val reply = Reply(writeCall, hold = CompletableDeferred())
        g.replies(reply, Reply(ScriptedProvider.text("Written.")))
        g.runner.send(chat, "write a file")
        reply.asked.await()
        // Deleted while the model answered: by a delete that didn't stop the run first (it lost the race, or its wait ran out).
        g.conversations.delete(chat)
        reply.hold!!.complete(Unit)
        until("the run ended") { g.runner.states.value[chat]?.running != true }
        withContext(Dispatchers.Default) { delay(200) }

        assertFalse(g.workspace.resolve("gone.md").exists())
        assertEquals(1, g.requests.count { it.url.host == "llm.test" })
    }

    @Test
    fun `no approval is asked for a deleted chat`() = runTest {
        val g = graph(settings.copy(toolPolicies = mapOf("write_file" to ToolPolicy.ASK)))
        val chat = g.conversations.create(settings.defaultProviderId).id
        val reply = Reply(writeCall, hold = CompletableDeferred())
        g.replies(reply, Reply(ScriptedProvider.text("Written.")))
        var asked = false
        val watching = backgroundScope.launch { g.runner.states.collect { if (it[chat]?.approvals?.isNotEmpty() == true) asked = true } }
        g.runner.send(chat, "write a file")
        reply.asked.await()
        g.conversations.delete(chat)
        reply.hold!!.complete(Unit)
        until("the run ended") { g.runner.states.value[chat]?.running != true }
        withContext(Dispatchers.Default) { delay(200) }
        watching.cancel()

        assertFalse(asked, "an approval card for a chat that's gone")
        assertFalse(g.workspace.resolve("gone.md").exists())
    }

    @Test
    fun `deleting a chat stops its scheduled run too, and waits for it`() = runTest {
        val g = graph(settings)
        val chat = g.conversations.create(settings.defaultProviderId).id
        // The model never answers: the run would wait for it until the scheduled run's time limit.
        val reply = Reply(writeCall, hold = CompletableDeferred())
        g.replies(reply)
        val run = async { g.runner.runInBackground(chat, "write a file") }
        reply.asked.await()

        g.runner.forget(chat)
        until("the scheduled run ended") { run.isCompleted }
        assertEquals(TaskOutcome.STOPPED, run.await().outcome)
        assertEquals(0, g.runner.activeCount)
    }
}
