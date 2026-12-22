package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ChatImportSource
import dev.locus.core.model.Role
import dev.locus.core.model.SubagentStatus
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * How a run takes a chat and what it does after its first turn: nothing runs in an imported chat, a message
 * queued during a turn that failed waits for the user, a helper's report that came in during the turn is added
 * and the agent continues, a report that arrives later while Android refuses the service waits for a tap, and
 * a report a run took just as it was stopped is still stored. Pinned before AgentRunner.startRun is split (#359).
 */
class StartRunTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("agent_spawn" to ToolPolicy.ALLOW),
    )

    private fun TestGraph.chatRequests() = requests.count { it.url.host == "llm.test" }

    private fun body(request: io.ktor.client.request.HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun io.ktor.client.engine.mock.MockRequestHandleScope.sse(text: String) =
        respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))

    private suspend fun <T> real(block: suspend () -> T): T = withContext(Dispatchers.Default) { withTimeout(20_000) { block() } }

    private val spawn = ScriptedProvider.toolCall(
        "s1", "agent_spawn",
        buildJsonObject {
            put("type", "researcher")
            put("task", RIDDLE)
            put("background", true)
        }.toString(),
    )

    @Test
    fun `nothing runs in an imported chat`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        g.http = { respond("", HttpStatusCode.NotFound) }
        val chat = g.importChat(ChatImportSource.CHATGPT, "abc", "Trip ideas", listOf("Where to go?", "Lisbon."))
        val runner = g.runner
        runCurrent()

        runner.resume(chat)
        runCurrent()

        assertEquals(0, g.chatRequests())
        assertFalse(runner.states.value[chat]?.running == true)
        assertEquals(listOf(Role.USER, Role.ASSISTANT), g.conversations.history(chat).map { it.role })
    }

    @Test
    fun `a message queued during a turn that fails waits for the user`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val asked = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host == "llm.test") {
                asked.complete(Unit)
                release.await()
                respond("""{"error":{"message":"bad request"}}""", HttpStatusCode.BadRequest, headersOf(HttpHeaders.ContentType, "application/json"))
            } else {
                respond("", HttpStatusCode.NotFound)
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "first")
        real { asked.await() }
        runner.send(chat, "second")
        real { runner.states.first { it[chat]?.queued?.size == 1 } }
        release.complete(Unit)

        val done = real { runner.states.first { it[chat]?.running == false } }.getValue(chat)
        assertNotNull(done.error)
        assertEquals(listOf("second"), done.queued.map { it.text })
        assertEquals(1, g.chatRequests())
        assertEquals(1, g.conversations.history(chat).count { it.role == Role.USER })
    }

    @Test
    fun `a helper's report that came in during the turn is added when it ends, and the agent continues`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "[sub-agent report]" in sent -> sse(ScriptedProvider.text("The answer is 42."))
                    "\"tool_call_id\":\"s1\"" in sent -> {
                        // The parent's turn ends only once the helper's report is waiting.
                        while (!g.subagents.engine.hasUncollected(chat)) delay(10)
                        sse(ScriptedProvider.text("A helper is on it."))
                    }
                    RIDDLE in sent -> sse(ScriptedProvider.text("Finding: 42."))
                    else -> sse(spawn)
                }
            }
        }
        val runner = g.runner
        runCurrent()

        runner.send(chat, "solve the riddle")
        real { runner.states.first { it[chat]?.running == false && g.conversations.history(chat).lastOrNull()?.text == "The answer is 42." } }

        val history = g.conversations.history(chat)
        assertEquals(1, history.count { it.role == Role.USER && "[sub-agent report]" in it.text })
        assertEquals(listOf(Role.USER, Role.ASSISTANT, Role.TOOL, Role.ASSISTANT, Role.USER, Role.ASSISTANT), history.map { it.role })
        assertFalse(g.subagents.engine.hasUncollected(chat))
        assertNull(runner.states.value.getValue(chat).error)
    }

    @Test
    fun `a helper's report after the turn waits for a tap when Android refuses the service`() = runTest {
        // Driven with runCurrent() only, never waited for in real time: the clock stays put, so the helper's time limit
        // (on this scheduler) can't run out while the test looks away and end it before the service is refused (#814).
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val helperAsked = CompletableDeferred<Unit>()
        val releaseHelper = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "\"tool_call_id\":\"s1\"" in sent -> sse(ScriptedProvider.text("A helper is on it."))
                    RIDDLE in sent -> {
                        helperAsked.complete(Unit)
                        releaseHelper.await()
                        sse(ScriptedProvider.text("Finding: 42."))
                    }
                    else -> sse(spawn)
                }
            }
        }
        val runner = g.runner
        val posted = mutableListOf<Pair<String, String>>()
        runner.onBackgroundStartRefused = { id, title, _ -> posted += id to dev.locus.core.data.EnglishResources.render(title) }
        runCurrent()

        runner.send(chat, "solve the riddle")
        runCurrent()
        assertTrue(helperAsked.isCompleted)
        assertFalse(runner.states.value.getValue(chat).running)
        assertEquals("A helper is on it.", g.conversations.history(chat).last().text)
        g.context.refuseForegroundServices = true
        releaseHelper.complete(Unit)
        runCurrent()

        val waiting = runner.states.value.getValue(chat)
        assertTrue(waiting.interrupted)
        assertFalse(waiting.running)
        assertEquals(RunNote.BackgroundRefused(helper = true), waiting.noticeNote)
        assertEquals(chat, posted.single().first)
        assertEquals(3, g.chatRequests())
        assertTrue(g.subagents.engine.hasUncollected(chat), "the report waits for Continue")
        // The helper finished on its own: no time limit ended it.
        val helper = g.subagents.engine.states.value.values.single { it.parentConversationId == chat }
        assertEquals(SubagentStatus.COMPLETED, helper.status)
        assertNull(helper.stop)

        // The tap: Continue adds the helper's real report, and the agent goes on with it.
        g.context.refuseForegroundServices = false
        runner.resume(chat)
        runCurrent()
        val report = g.conversations.history(chat).single { it.role == Role.USER && "[sub-agent report]" in it.text }
        assertTrue("Finding: 42." in report.text, report.text)
        assertFalse(runner.states.value.getValue(chat).running)
        assertEquals(4, g.chatRequests())
    }

    @Test
    fun `a helper's report taken as the run is stopped is kept in the chat, once`() = runTest {
        val g = TestGraph(backgroundScope, settings)
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        // An empty chat: adopting it holds the chats' write lock for as long as its row takes (ConversationRepository.adoptForAgent).
        val other = g.conversations.create(ScriptedProvider.config.id).id
        val helperAsked = CompletableDeferred<Unit>()
        val releaseHelper = CompletableDeferred<Unit>()
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "[sub-agent report]" in sent -> sse(ScriptedProvider.text("The answer is 42."))
                    "\"tool_call_id\":\"s1\"" in sent -> sse(ScriptedProvider.text("A helper is on it."))
                    RIDDLE in sent -> {
                        helperAsked.complete(Unit)
                        releaseHelper.await()
                        sse(ScriptedProvider.text("Finding: 42."))
                    }
                    else -> sse(spawn)
                }
            }
        }
        val runner = g.runner
        runCurrent()
        runner.send(chat, "solve the riddle")
        runCurrent()
        assertTrue(helperAsked.isCompleted)
        assertFalse(runner.states.value.getValue(chat).running)

        // The run the report starts finds the store busy: it has taken the report and waits to store it.
        val storing = CompletableDeferred<Unit>()
        val unlock = CompletableDeferred<Unit>()
        backgroundScope.launch {
            runner.states.first { it[chat]?.running == true }
            g.conversations.adoptForAgent(other) { storing.complete(Unit); unlock.await(); null }
        }
        runCurrent()
        releaseHelper.complete(Unit)
        runCurrent()
        assertTrue(storing.isCompleted)
        assertTrue(runner.states.value.getValue(chat).running)
        assertFalse(g.subagents.engine.hasUncollected(chat), "the run took the report")
        assertTrue(g.conversations.history(chat).none { "[sub-agent report]" in it.text })

        // Stop, then the store is free.
        runner.cancel(chat)
        unlock.complete(Unit)
        runCurrent()

        assertFalse(runner.states.value.getValue(chat).running)
        assertEquals(3, g.chatRequests(), "nothing asked the model after Stop")
        val reports = g.conversations.history(chat).filter { it.role == Role.USER && "[sub-agent report]" in it.text }
        assertEquals(1, reports.size, "the report is in the chat")
        assertTrue("Finding: 42." in reports.single().text, reports.single().text)

        // Continue: the agent goes on with it, and it isn't added again.
        runner.resume(chat)
        runCurrent()
        assertEquals(4, g.chatRequests())
        assertEquals("The answer is 42.", g.conversations.history(chat).last().text)
        assertEquals(1, g.conversations.history(chat).count { it.role == Role.USER && "[sub-agent report]" in it.text })
    }

    private companion object {
        const val RIDDLE = "Find the answer to the riddle of the river crossing. Report it in one line, with the reasoning that led to it, and nothing else."
    }
}
