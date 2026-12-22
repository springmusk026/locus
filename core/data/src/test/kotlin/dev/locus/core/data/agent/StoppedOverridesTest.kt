package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ApprovalDecision
import dev.locus.core.model.ReviewerMode
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Run anyway on several blocked calls while the turn's last reply streams: the turn's end runs them one by one
 * (AgentRunner.continueWithWaiting). Stop during one of them (#821): the one it stopped and every later one are
 * offered again, in their order, none of them run; and what already ran is kept in the chat.
 */
class StoppedOverridesTest {
    private val reviewed = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        reviewerMode = ReviewerMode.REVIEW_ASKS,
        // Set to Ask, so the reviewer's deny blocks them.
        toolPolicies = mapOf("write_file" to ToolPolicy.ASK, "weather" to ToolPolicy.ASK),
    )

    private class Reply(val body: String, val hold: CompletableDeferred<Unit>? = null) {
        val asked = CompletableDeferred<Unit>()
    }

    private fun OutgoingContent.text() = (this as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty()

    private fun isReview(body: String) = "safety reviewer for an AI agent" in body

    /** A reply that calls each of [calls] (id, tool, arguments) in one step. */
    private fun calls(vararg calls: Triple<String, String, String>): String {
        val list = calls.mapIndexed { i, (id, tool, args) ->
            buildJsonObject {
                put("index", i)
                put("id", id)
                put("function", buildJsonObject { put("name", tool); put("arguments", args) })
            }.toString()
        }
        return "data: {\"choices\":[{\"delta\":{\"tool_calls\":[${list.joinToString(",")}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
    }

    private val weather = Triple("c1", "weather", """{"place":"Pokhara"}""")

    private fun write(id: String, path: String) = Triple(id, "write_file", """{"path":"$path","content":"$id\n"}""")

    private class Fixture(val graph: TestGraph, val chat: String) {
        val runner get() = graph.runner
        val weatherAsked = CompletableDeferred<Unit>()

        /** Lets the weather service answer (with an error, which is a result too). */
        val weatherAnswers = CompletableDeferred<Unit>()
        fun state() = runner.states.value[chat] ?: RunState()
        suspend fun state(until: (RunState) -> Boolean): RunState = runner.states.first { until(it[chat] ?: RunState()) }[chat] ?: RunState()
        suspend fun history() = graph.conversations.history(chat)
        fun bodies(): List<String> = graph.requests.filter { it.url.host == "llm.test" }.map { (it.body as? OutgoingContent.ByteArrayContent)?.bytes()?.decodeToString().orEmpty() }
            .filterNot { "safety reviewer for an AI agent" in it }
    }

    /** Chat requests get [replies] in order; the reviewer denies everything; the weather service answers only once [Fixture.weatherAnswers]. */
    private fun Fixture.replies(vararg replies: Reply) {
        val queue = ArrayDeque(replies.toList())
        graph.http = { request ->
            when {
                request.url.host.endsWith("open-meteo.com") -> {
                    weatherAsked.complete(Unit)
                    weatherAnswers.await()
                    respond("", HttpStatusCode.NotFound)
                }
                request.url.host != "llm.test" -> respond("", HttpStatusCode.NotFound)
                isReview(request.body.text()) ->
                    respond(ScriptedProvider.text("""{"verdict":"deny","reason":"not part of the task"}"""), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                else -> {
                    val next = synchronized(queue) { queue.removeFirstOrNull() } ?: error("No scripted reply left")
                    next.asked.complete(Unit)
                    next.hold?.await()
                    respond(next.body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
                }
            }
        }
    }

    private suspend fun TestScope.fixture(): Fixture {
        val g = TestGraph(backgroundScope, reviewed, dispatcher = StandardTestDispatcher(testScheduler))
        return Fixture(g, g.conversations.create(reviewed.defaultProviderId).id)
    }

    /** Three calls blocked in one step; Run anyway on each while the last reply streams, so they wait for the turn's end. */
    private suspend fun Fixture.threeQueued(first: Triple<String, String, String>, chosen: List<String> = listOf("c1", "c2", "c3")): Reply {
        val last = Reply(ScriptedProvider.text("I couldn't do those."), hold = CompletableDeferred())
        replies(Reply(calls(first, write("c2", "two.md"), write("c3", "three.md"))), last, Reply(ScriptedProvider.text("never asked")))
        runner.send(chat, "do three things")
        last.asked.await()
        state { it.reviewerBlocks.size == 3 }
        chosen.forEach { runner.runAnyway(chat, it) }
        val queued = state { b -> b.reviewerBlocks.count { it.queued } == chosen.size }
        assertTrue(queued.running)
        return last
    }

    /**
     * Ends the turn, so the first chosen call (the weather) runs, and returns with it done but its result waiting to be
     * stored: the store is taken (adopting the empty chat [other] holds the chats' write lock, ConversationRepository.adoptForAgent)
     * while the call is held at its request, so nothing depends on seeing a short state in time.
     */
    private suspend fun Fixture.firstResultWaitsToBeStored(test: TestScope, last: Reply, other: String): CompletableDeferred<Unit> {
        val storing = CompletableDeferred<Unit>()
        val unlock = CompletableDeferred<Unit>()
        last.hold!!.complete(Unit)
        weatherAsked.await()
        test.backgroundScope.launch { graph.conversations.adoptForAgent(other) { storing.complete(Unit); unlock.await(); null } }
        storing.await()
        weatherAnswers.complete(Unit)
        state { it.activeTool == null }
        test.runCurrent()
        return unlock
    }

    @Test
    fun `Stop during the first of three run-anyway calls offers all three again, in order, and runs none`() = runTest {
        val f = fixture()
        val last = f.threeQueued(weather)

        last.hold!!.complete(Unit)
        f.weatherAsked.await()
        runCurrent()
        assertEquals("weather", f.state().activeTool)
        f.runner.cancel(f.chat)
        val stopped = f.state { !it.running }
        runCurrent()

        assertEquals(listOf("c1", "c2", "c3"), f.state().reviewerBlocks.map { it.callId })
        assertTrue(f.state().reviewerBlocks.none { it.queued }, "${f.state().reviewerBlocks}")
        // The one Stop cut off had begun (it may have done part of its work); the later ones never began.
        assertEquals(
            listOf(ReviewerBlock.Interruption.CUT_OFF, ReviewerBlock.Interruption.NOT_STARTED, ReviewerBlock.Interruption.NOT_STARTED),
            f.state().reviewerBlocks.map { it.interruption },
        )
        assertFalse(stopped.running)
        assertFalse(f.graph.workspace.resolve("two.md").exists())
        assertFalse(f.graph.workspace.resolve("three.md").exists())
        assertTrue(f.history().none { it.role == Role.USER && "Run anyway" in it.text })
        assertEquals(2, f.bodies().size, "nothing asked the model after Stop")

        // Each can still be run with a tap.
        f.replies(Reply(ScriptedProvider.text("Thanks, two is written.")))
        f.runner.runAnyway(f.chat, "c2")
        f.state { !it.running && f.bodies().size == 3 }
        assertEquals("c2\n", f.graph.workspace.resolve("two.md").readText())
        assertEquals(listOf("c1", "c3"), f.state().reviewerBlocks.map { it.callId })
        assertEquals(listOf(ReviewerBlock.Interruption.CUT_OFF, ReviewerBlock.Interruption.NOT_STARTED), f.state().reviewerBlocks.map { it.interruption })
    }

    @Test
    fun `Run anyway tapped while the stopped run is still ending runs the call once it has ended`() = runTest {
        val f = fixture()
        val other = f.graph.conversations.create(reviewed.defaultProviderId).id
        val last = f.threeQueued(weather, chosen = listOf("c1", "c2"))
        val unlock = f.firstResultWaitsToBeStored(this, last, other)
        f.runner.cancel(f.chat)
        // The stopped run still stores the first call's result, so it holds the chat. A second tap adds nothing.
        f.replies(Reply(ScriptedProvider.text("Three is written.")))
        f.runner.runAnyway(f.chat, "c3")
        f.runner.runAnyway(f.chat, "c3")
        assertFalse(f.graph.workspace.resolve("three.md").exists())
        unlock.complete(Unit)

        f.state { !it.running && f.graph.workspace.resolve("three.md").exists() }
        runCurrent()
        assertEquals(1, f.history().count { it.role == Role.USER && it.text.startsWith("Run anyway") && "three.md" in it.text })
        assertEquals("c3\n", f.graph.workspace.resolve("three.md").readText())
        // The one chosen before the Stop waits for another tap.
        assertEquals(listOf("c2" to ReviewerBlock.Interruption.NOT_STARTED), f.state().reviewerBlocks.map { it.callId to it.interruption })
        assertFalse(f.graph.workspace.resolve("two.md").exists())
    }

    @Test
    fun `two quick taps on Run anyway in an idle chat run the call once`() = runTest {
        val f = fixture()
        f.replies(Reply(calls(write("c1", "one.md"))), Reply(ScriptedProvider.text("I couldn't.")), Reply(ScriptedProvider.text("Written.")), Reply(ScriptedProvider.text("Twice?")))
        f.runner.send(f.chat, "write it")
        f.state { !it.running && it.reviewerBlocks.size == 1 }
        runCurrent()

        f.runner.runAnyway(f.chat, "c1")
        f.runner.runAnyway(f.chat, "c1")
        f.state { !it.running && f.bodies().size == 3 }
        runCurrent()

        assertEquals("c1\n", f.graph.workspace.resolve("one.md").readText())
        assertEquals(3, f.bodies().size)
        assertEquals(1, f.graph.conversations.observeAudit().first().count { it.callId == "c1" && it.decision == dev.locus.core.model.ApprovalDecision.USER_APPROVED })
    }

    @Test
    fun `Stop while the first run-anyway call's result is being stored keeps that result and offers the rest again`() = runTest {
        val f = fixture()
        // An empty chat: adopting it holds the chats' write lock for as long as its row takes (ConversationRepository.adoptForAgent).
        val other = f.graph.conversations.create(reviewed.defaultProviderId).id
        val last = f.threeQueued(weather)

        val unlock = f.firstResultWaitsToBeStored(this, last, other)
        f.runner.cancel(f.chat)
        unlock.complete(Unit)
        f.state { !it.running }
        runCurrent()

        val ran = f.history().filter { it.role == Role.USER && it.text.startsWith("Run anyway") }
        assertEquals(1, ran.size, "the call that ran is in the chat")
        assertEquals(1, f.graph.conversations.observeAudit().first().count { it.decision == ApprovalDecision.USER_APPROVED })
        assertEquals(listOf("c2", "c3"), f.state().reviewerBlocks.map { it.callId })
        assertTrue(f.state().reviewerBlocks.none { it.queued }, "${f.state().reviewerBlocks}")
        assertTrue(f.state().reviewerBlocks.all { it.interruption == ReviewerBlock.Interruption.NOT_STARTED })
        assertFalse(f.graph.workspace.resolve("two.md").exists())
        assertFalse(f.graph.workspace.resolve("three.md").exists())
        assertEquals(2, f.bodies().size, "nothing asked the model after Stop")
    }
}
