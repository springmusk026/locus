package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Role
import dev.locus.core.model.TaskBudget
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * After Stop nothing starts the chat again by itself (#821): not a helper's report that was already waiting or that
 * comes later, not a queued message, not the turn's end after Stop at a budget pause, not a deleted chat's report.
 * What arrived stays in the chat, and one tap (Continue, or Send for queued messages) goes on with it. Something the
 * user does to go on (a new message) lifts that, and a chat that wasn't stopped still continues by itself.
 * Driven with runCurrent() only, on virtual time, as StartRunTest is.
 */
class StopStaysStoppedTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("agent_spawn" to ToolPolicy.ALLOW),
    )

    private fun TestGraph.chatRequests() = requests.count { it.url.host == "llm.test" }

    private fun body(request: io.ktor.client.request.HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.sse(text: String) =
        respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))

    private val spawn = ScriptedProvider.toolCall(
        "s1", "agent_spawn",
        buildJsonObject {
            put("type", "researcher")
            put("task", RIDDLE)
            put("background", true)
        }.toString(),
    )

    private suspend fun TestGraph.reports(chat: String) = conversations.history(chat).filter { it.role == Role.USER && "[sub-agent report]" in it.text }

    /**
     * The chat's agent starts a background helper, which finishes at once; the agent's next request never answers
     * ([parentAnswers] false), so the report waits while the turn is still going. With [parentAnswers], the turn ends
     * with "A helper is on it." and the helper waits for [releaseHelper].
     */
    private class Script(val parentAnswers: Boolean) {
        val parentAsked = CompletableDeferred<Unit>()
        val releaseHelper = CompletableDeferred<Unit>()
    }

    private fun TestGraph.helperScript(script: Script) {
        http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "[sub-agent report]" in sent -> sse(ScriptedProvider.text("The answer is 42."))
                    "\"tool_call_id\":\"s1\"" in sent -> {
                        script.parentAsked.complete(Unit)
                        if (!script.parentAnswers) awaitCancellation()
                        sse(ScriptedProvider.text("A helper is on it."))
                    }
                    RIDDLE in sent -> {
                        if (script.parentAnswers) script.releaseHelper.await()
                        sse(ScriptedProvider.text("Finding: 42."))
                    }
                    else -> sse(spawn)
                }
            }
        }
    }

    /** Sends the task and returns once the helper's report waits while the agent's turn still runs. */
    private suspend fun kotlinx.coroutines.test.TestScope.reportWaitingMidTurn(g: TestGraph, chat: String) {
        g.helperScript(Script(parentAnswers = false))
        g.runner
        runCurrent()
        g.runner.send(chat, "solve the riddle")
        runCurrent()
        assertTrue(g.runner.states.value.getValue(chat).running)
        assertTrue(g.subagents.engine.hasUncollected(chat), "the report waits for the turn's end")
        assertEquals(3, g.chatRequests())
    }

    @Test
    fun `Stop with a helper's report waiting asks nothing more, keeps the report once, and Continue goes on with it once`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        reportWaitingMidTurn(g, chat)

        g.runner.cancel(chat)
        runCurrent()

        val stopped = g.runner.states.value.getValue(chat)
        assertFalse(stopped.running)
        assertEquals(3, g.chatRequests(), "nothing asked the model after Stop")
        val report = g.reports(chat).single()
        assertTrue("Finding: 42." in report.text, report.text)
        assertTrue(stopped.interrupted, "the chat offers Continue")
        assertFalse(g.subagents.engine.hasUncollected(chat))

        // One tap: Continue goes on with the report, which isn't added again.
        g.runner.resume(chat)
        runCurrent()
        assertEquals(4, g.chatRequests())
        assertEquals("The answer is 42.", g.conversations.history(chat).last().text)
        assertEquals(1, g.reports(chat).size)
    }

    @Test
    fun `a helper's report that comes after the stopped run has ended doesn't start the chat`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        reportWaitingMidTurn(g, chat)
        // Off while the run ends, so its end leaves the report alone: it stands for one that comes in later.
        g.settingsRepository.setSubagentReportsContinue(false)
        runCurrent()
        g.runner.cancel(chat)
        runCurrent()
        assertFalse(g.runner.states.value.getValue(chat).running)
        assertTrue(g.subagents.engine.hasUncollected(chat))

        g.settingsRepository.setSubagentReportsContinue(true)
        g.subagents.parent!!.backgroundFinished(chat)
        runCurrent()

        assertEquals(3, g.chatRequests(), "nothing asked the model after Stop")
        assertFalse(g.runner.states.value.getValue(chat).running)
        assertEquals(1, g.reports(chat).size, "the report is in the chat")
        assertTrue(g.runner.states.value.getValue(chat).interrupted)

        g.runner.resume(chat)
        runCurrent()
        assertEquals(4, g.chatRequests())
        assertEquals(1, g.reports(chat).size)
    }

    @Test
    fun `with reports set not to continue, Stop leaves a waiting report as before`() = runTest {
        val g = TestGraph(backgroundScope, settings.copy(subagentReportsContinue = false))
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        reportWaitingMidTurn(g, chat)

        g.runner.cancel(chat)
        runCurrent()

        assertEquals(3, g.chatRequests())
        assertTrue(g.reports(chat).isEmpty())
        assertTrue(g.subagents.engine.hasUncollected(chat))
    }

    @Test
    fun `a message queued before Stop waits for Send, and nothing else sends it`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val asked = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else if ("zebra-two" in body(request)) {
                sse(ScriptedProvider.text("Got the second one."))
            } else {
                asked.complete(Unit)
                awaitCancellation()
            }
        }
        g.runner
        runCurrent()
        g.runner.send(chat, "first")
        runCurrent()
        assertTrue(asked.isCompleted)
        g.runner.send(chat, "zebra-two")
        runCurrent()
        assertEquals(listOf("zebra-two"), g.runner.states.value.getValue(chat).queued.map { it.text })

        g.runner.cancel(chat)
        runCurrent()
        // What a turn's end, a dismissed parked card or a taken-over scheduled run would do with it.
        g.runner.resumeAutomatically(chat)
        runCurrent()

        val stopped = g.runner.states.value.getValue(chat)
        assertFalse(stopped.running)
        assertEquals(1, g.chatRequests(), "nothing asked the model after Stop")
        assertEquals(listOf("zebra-two"), stopped.queued.map { it.text })

        // Send (the banner's) goes on with it, once.
        g.runner.resume(chat)
        runCurrent()
        assertEquals(2, g.chatRequests())
        assertEquals("Got the second one.", g.conversations.history(chat).last().text)
        assertEquals(1, g.conversations.history(chat).count { it.role == Role.USER && it.text == "zebra-two" })
        assertTrue(g.runner.states.value.getValue(chat).queued.isEmpty())
    }

    @Test
    fun `a new message after Stop lifts it, and a helper's later report continues the chat by itself again`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val script = Script(parentAnswers = true)
        g.helperScript(script)
        g.runner
        runCurrent()
        // Stop with nothing running: nothing may start the chat by itself from here.
        g.runner.cancel(chat)
        g.runner.resumeAutomatically(chat)
        runCurrent()
        assertEquals(0, g.chatRequests())

        g.runner.send(chat, "solve the riddle")
        runCurrent()
        assertFalse(g.runner.states.value.getValue(chat).running)
        assertEquals("A helper is on it.", g.conversations.history(chat).last().text)
        script.releaseHelper.complete(Unit)
        runCurrent()

        assertEquals(4, g.chatRequests())
        assertEquals("The answer is 42.", g.conversations.history(chat).last().text)
        assertEquals(1, g.reports(chat).size)
    }

    @Test
    fun `a message queued during a turn goes on by itself when the turn ends`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val release = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else if ("zebra-two" in body(request)) {
                sse(ScriptedProvider.text("Got the second one."))
            } else {
                release.await()
                sse(ScriptedProvider.text("Got the first one."))
            }
        }
        g.runner
        runCurrent()
        g.runner.send(chat, "first")
        runCurrent()
        g.runner.send(chat, "zebra-two")
        runCurrent()
        release.complete(Unit)
        runCurrent()

        assertEquals(2, g.chatRequests())
        assertEquals("Got the second one.", g.conversations.history(chat).last().text)
        assertTrue(g.runner.states.value.getValue(chat).queued.isEmpty())
    }

    @Test
    fun `deleting a chat with a helper's report waiting asks nothing more`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        reportWaitingMidTurn(g, chat)

        g.runner.forget(chat)
        runCurrent()

        assertEquals(3, g.chatRequests())
        assertFalse(g.runner.states.value[chat]?.running == true)
    }

    @Test
    fun `Stop at a budget pause leaves a message queued meanwhile for Send`() = runTest {
        val g = TestGraph(backgroundScope, settings.copy(taskBudget = TaskBudget(tokens = 1)))
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        // A call that reports token use, so the 1-token budget is spent at the next step boundary.
        val spending = ScriptedProvider.toolCall("call-1", "no_such_tool", "{}").removeSuffix("data: [DONE]\n\n") +
            "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":5}}\n\ndata: [DONE]\n\n"
        g.http = { request ->
            if (request.url.host != "llm.test") respond("", HttpStatusCode.NotFound) else sse(spending)
        }
        g.runner
        runCurrent()
        g.runner.send(chat, "go")
        runCurrent()
        assertTrue(g.runner.states.value.getValue(chat).budgetPause != null)
        g.runner.send(chat, "and then this")
        runCurrent()

        g.runner.answerBudget(chat, continueTask = false)
        runCurrent()

        val stopped = g.runner.states.value.getValue(chat)
        assertFalse(stopped.running)
        assertEquals(null, stopped.budgetPause)
        assertEquals(1, g.chatRequests())
        assertEquals(listOf("and then this"), stopped.queued.map { it.text })
        assertTrue(g.conversations.history(chat).none { it.text == "and then this" })
    }

    /** Holds the chats' write lock (ConversationRepository.adoptForAgent on an empty chat) until [unlock]. */
    private fun kotlinx.coroutines.test.TestScope.holdStore(g: TestGraph, other: String, unlock: CompletableDeferred<Unit>) {
        backgroundScope.launch { g.conversations.adoptForAgent(other) { unlock.await(); null } }
        runCurrent()
    }

    @Test
    fun `Continue tapped while a stopped chat's report is being stored isn't lost`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val other = g.conversations.create(ScriptedProvider.config.id).id
        reportWaitingMidTurn(g, chat)
        val unlock = CompletableDeferred<Unit>()
        holdStore(g, other, unlock)
        g.runner.cancel(chat)
        runCurrent()
        assertFalse(g.runner.states.value.getValue(chat).running)
        assertTrue(g.reports(chat).isEmpty(), "the report waits to be stored")

        g.runner.resume(chat)
        unlock.complete(Unit)
        runCurrent()

        assertEquals(4, g.chatRequests(), "Continue went on")
        assertEquals("The answer is 42.", g.conversations.history(chat).last().text)
        assertEquals(1, g.reports(chat).size)
    }

    @Test
    fun `Continue then Stop while a stopped chat's report is being stored stays stopped`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val other = g.conversations.create(ScriptedProvider.config.id).id
        reportWaitingMidTurn(g, chat)
        val unlock = CompletableDeferred<Unit>()
        holdStore(g, other, unlock)
        g.runner.cancel(chat)
        runCurrent()

        g.runner.resume(chat)
        g.runner.cancel(chat)
        unlock.complete(Unit)
        runCurrent()

        assertEquals(3, g.chatRequests())
        assertEquals(1, g.reports(chat).size)
        assertTrue(g.runner.states.value.getValue(chat).interrupted)
    }

    @Test
    fun `a chat deleted while its stopped run's report is being stored gets nothing after forget returns`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val other = g.conversations.create(ScriptedProvider.config.id).id
        reportWaitingMidTurn(g, chat)
        val unlock = CompletableDeferred<Unit>()
        holdStore(g, other, unlock)
        g.runner.cancel(chat)
        runCurrent()

        val forgotten = backgroundScope.launch { g.runner.forget(chat) }
        runCurrent()
        assertFalse(forgotten.isCompleted, "waits for the report being stored")
        unlock.complete(Unit)
        runCurrent()
        assertTrue(forgotten.isCompleted)
        val kept = g.conversations.history(chat).size
        runCurrent()
        assertEquals(kept, g.conversations.history(chat).size)
        assertEquals(3, g.chatRequests())
    }

    @Test
    fun `a message sent while a stopped chat's report is being stored goes on with it`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val other = g.conversations.create(ScriptedProvider.config.id).id
        reportWaitingMidTurn(g, chat)
        val unlock = CompletableDeferred<Unit>()
        holdStore(g, other, unlock)
        g.runner.cancel(chat)
        runCurrent()
        assertTrue(g.reports(chat).isEmpty(), "the report waits to be stored")

        g.runner.send(chat, "zebra-three")
        unlock.complete(Unit)
        runCurrent()

        assertEquals(4, g.chatRequests(), "the message went")
        assertTrue(g.runner.states.value.getValue(chat).queued.isEmpty())
        assertEquals(1, g.conversations.history(chat).count { it.role == Role.USER && it.text == "zebra-three" })
        assertEquals(1, g.reports(chat).size)
    }

    @Test
    fun `a scheduled run in a chat the user stopped before still runs`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.http = { request -> if (request.url.host != "llm.test") respond("", HttpStatusCode.NotFound) else sse(ScriptedProvider.text("Nothing new today.")) }
        g.runner
        runCurrent()
        g.runner.cancel(chat)

        val run = g.runner.runInBackground(chat, "check the news")

        assertEquals(dev.locus.core.model.TaskOutcome.DONE, run.outcome)
        assertEquals("Nothing new today.", run.answer)
        assertEquals(1, g.chatRequests())
    }

    private companion object {
        const val RIDDLE = "Find the answer to the riddle of the river crossing. Report it in one line, with the reasoning that led to it, and nothing else."
    }
}
