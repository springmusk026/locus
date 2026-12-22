package dev.locus.core.data.agent

import dev.locus.core.llm.ModelRun
import dev.locus.core.model.AppSettings
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpRequestPipeline
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * Every model request of an agent run carries the run's [ModelRun] into the model's `stream()` (#811): a run the user
 * started, a scheduled run and a background helper that outlives its parent's run. Its job is active through a long
 * tool call and a pending approval, and completed once the run has ended, which is what keeps an on-device model
 * loaded meanwhile (core/ondevice `RunHolds`). Seen where the provider's HTTP request is made, inside the stream.
 */
class ModelRunTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("fetch_url" to ToolPolicy.ALLOW, "agent_spawn" to ToolPolicy.ALLOW),
    )

    /** The page fetch_url reads: at the provider's own address, so no DNS lookup or address check stands in the way. */
    private val fetch = ScriptedProvider.toolCall("f1", "fetch_url", """{"url":"https://llm.test/page"}""")
    private val write = ScriptedProvider.toolCall("w1", "write_file", """{"path":"notes.md","content":"hello"}""")

    /** A chat request's [ModelRun] job, null when it had none, in the order the requests were made. */
    private class Seen {
        val runs: MutableList<Job?> = CopyOnWriteArrayList()
    }

    private fun TestScope.graph(): Pair<TestGraph, Seen> {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val seen = Seen()
        // Runs inside the model's stream, in the coroutine that collects it: what an on-device model's withEngine sees.
        g.httpClient.requestPipeline.intercept(HttpRequestPipeline.Before) {
            val run = currentCoroutineContext()[ModelRun]?.job
            run?.let { context.attributes.put(RUN, it) }
            val url = context.url.build()
            if (url.host == "llm.test" && url.encodedPath.endsWith("/chat/completions")) seen.runs += run
        }
        return g to seen
    }

    private fun MockRequestHandleScope.sse(text: String) = respond(text, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))

    private fun body(request: HttpRequestData) = (request.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()

    private fun HttpRequestData.isChat() = url.host == "llm.test" && url.encodedPath.endsWith("/chat/completions")

    @Test fun `a run the user started carries its job through a long tool call and a pending approval`() = runTest {
        val (g, seen) = graph()
        val fetching = CompletableDeferred<Unit>()
        val fetched = CompletableDeferred<Unit>()
        g.http = { request ->
            val sent = if (request.isChat()) body(request) else ""
            when {
                !request.isChat() && request.url.encodedPath == "/page" -> {
                    fetching.complete(Unit)
                    fetched.await()
                    respond("The page.", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/plain"))
                }
                !request.isChat() -> respond("", HttpStatusCode.NotFound)
                "\"tool_call_id\":\"w1\"" in sent -> sse(ScriptedProvider.text("Saved."))
                "\"tool_call_id\":\"f1\"" in sent -> sse(write)
                else -> sse(fetch)
            }
        }
        val runner = g.runner
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        runCurrent()

        runner.send(chat, "read the page and save a note")
        fetching.await()
        val run = assertNotNull(seen.runs.single(), "the first request carries the run")
        assertTrue(run.isActive, "active during the tool call")

        fetched.complete(Unit)
        val card = runner.states.first { it[chat]?.approvals?.isNotEmpty() == true }.getValue(chat).approvals.single()
        assertTrue(run.isActive, "active while the approval waits")
        assertEquals(listOf<Job?>(run, run), seen.runs.toList())

        runner.answer(card.key, true)
        runner.states.first { it[chat]?.running == false && it[chat]?.approvals?.isEmpty() == true }
        run.join()
        assertTrue(run.isCompleted, "completed after the run")
        assertEquals(listOf<Job?>(run, run, run), seen.runs.toList())
    }

    @Test fun `a scheduled run carries its job through a long tool call, completed when it ends`() = runTest {
        val (g, seen) = graph()
        val fetching = CompletableDeferred<Unit>()
        val fetched = CompletableDeferred<Unit>()
        g.http = { request ->
            when {
                !request.isChat() && request.url.encodedPath == "/page" -> {
                    fetching.complete(Unit)
                    fetched.await()
                    respond("Rain at noon.", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/plain"))
                }
                !request.isChat() -> respond("", HttpStatusCode.NotFound)
                "\"tool_call_id\":\"f1\"" in body(request) -> sse(ScriptedProvider.text("It will rain at noon."))
                else -> sse(fetch)
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        runCurrent()

        val result = async { g.runner.runInBackground(chat, "Will it rain?") }
        fetching.await()
        val run = assertNotNull(seen.runs.single())
        assertTrue(run.isActive, "active during the tool call")

        fetched.complete(Unit)
        assertEquals("It will rain at noon.", result.await().text)
        run.join()
        assertEquals(listOf<Job?>(run, run), seen.runs.toList())
    }

    @Test fun `a background helper carries a job of its own that outlives the parent's run`() = runTest {
        val (g, seen) = graph()
        val helperAsked = CompletableDeferred<Job?>()
        val releaseHelper = CompletableDeferred<Unit>()
        val spawn = ScriptedProvider.toolCall(
            "s1", "agent_spawn",
            buildJsonObject {
                put("type", "researcher")
                put("task", RIDDLE)
                put("background", true)
            }.toString(),
        )
        g.http = { request ->
            if (!request.isChat()) {
                respond("", HttpStatusCode.NotFound)
            } else {
                val sent = body(request)
                when {
                    "[sub-agent report]" in sent -> sse(ScriptedProvider.text("The answer is 42."))
                    "\"tool_call_id\":\"s1\"" in sent -> sse(ScriptedProvider.text("A helper is on it."))
                    RIDDLE in sent -> {
                        helperAsked.complete(request.attributes.getOrNull(RUN))
                        releaseHelper.await()
                        sse(ScriptedProvider.text("Finding: 42."))
                    }
                    else -> sse(spawn)
                }
            }
        }
        val runner = g.runner
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        runCurrent()

        runner.send(chat, "solve the riddle")
        val helper = assertNotNull(helperAsked.await(), "the helper's request carries a run")
        runner.states.first { it[chat]?.running == false && g.conversations.history(chat).lastOrNull()?.text == "A helper is on it." }
        val parent = assertNotNull(seen.runs.first())
        parent.join()
        assertNotSame(parent, helper)
        assertTrue(helper.isActive, "the helper still works after its parent's run ended")

        releaseHelper.complete(Unit)
        helper.join()
        runner.states.first { it[chat]?.running == false && g.conversations.history(chat).lastOrNull()?.text == "The answer is 42." }
        assertTrue(seen.runs.all { it != null }, "every request of a run carries one")
    }

    private companion object {
        val RUN = AttributeKey<Job>("ModelRun")
        const val RIDDLE = "Find the answer to the riddle of the river crossing. Report it in one line, with the reasoning that led to it, and nothing else."
    }
}
