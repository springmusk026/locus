package dev.locus.core.agent

import dev.locus.core.llm.OpenAiChatModel
import dev.locus.core.model.ApiFormat
import dev.locus.core.model.AuditEntry
import dev.locus.core.model.Conversation
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.ProviderConfig
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.model.ToolRisk
import dev.locus.core.model.ToolSpec
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** SSE streams that break mid-response, over a real adapter and Ktor's MockEngine. */
class StreamDropRetryTest {
    private val conversation = Conversation("c", "t", "p", "system", 0, 0)
    private val user = Message("u", "c", Role.USER, listOf(Part.Text("go")), 0)
    private val config = ProviderConfig("p", "Groq", ApiFormat.OPENAI_CHAT, "https://api.groq.com/openai/v1", "m")

    private fun chunk(json: String) = "data: $json\n\n"
    private val text = { t: String -> chunk("""{"choices":[{"delta":{"content":"$t"}}]}""") }
    private val stop = chunk("""{"choices":[{"delta":{},"finish_reason":"stop"}]}""") + "data: [DONE]\n\n"
    private val toolStart = chunk("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call1","type":"function","function":{"name":"touch","arguments":"{\"pa"}}]}}]}""")

    /** Every event the loop has emitted, so a dropping body knows how far the reader got. */
    private val seen = Channel<AgentEvent>(Channel.UNLIMITED)

    /**
     * A body that sends [partial] and then fails like a reset connection. The reset waits until the loop
     * has emitted [lastEvent], the event [partial]'s final chunk produces, so the reader has taken every
     * written byte (a failed channel drops what's still buffered) however slow the machine is.
     */
    private fun dropping(partial: String, lastEvent: (AgentEvent) -> Boolean): () -> ByteReadChannel = {
        val channel = ByteChannel()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                channel.writeStringUtf8(partial)
                channel.flush()
                withTimeout(READER_TIMEOUT_MS) { for (event in seen) if (lastEvent(event)) break }
            } finally {
                // Always reset, so a reader that never got the event fails the test instead of hanging on it.
                channel.cancel(IOException("Connection reset"))
            }
        }
        channel
    }

    private fun droppingText(partial: String) = dropping(partial) { it is AgentEvent.TextDelta }

    /** Runs the loop and records each event for [dropping]. */
    private suspend fun AgentLoop.events() = run(conversation, listOf(user)).onEach { seen.trySend(it) }.toList()

    private fun full(body: String): () -> ByteReadChannel = { ByteReadChannel(body) }

    /** Each request takes the next body; the last one repeats. */
    private fun client(vararg bodies: () -> ByteReadChannel): Pair<HttpClient, () -> Int> {
        var n = 0
        val client = HttpClient(MockEngine {
            val body = bodies[minOf(n++, bodies.lastIndex)]()
            respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        })
        return client to { n }
    }

    private class Touch : Tool {
        var runs = 0
        override val risk = ToolRisk.READ
        override val spec = ToolSpec("touch", "test", ObjectSchema().string("path", "p").build())
        override fun describe(args: JsonObject) = "touch"
        override suspend fun execute(args: JsonObject): ToolResult = ToolResult("ok").also { runs++ }
    }

    private class Store : TranscriptStore {
        val messages = mutableListOf<Message>()
        override suspend fun append(message: Message) { messages += message }
        override suspend fun record(entry: AuditEntry) = Unit
    }

    private var id = 0
    private fun loop(client: HttpClient, tool: Touch, store: Store) =
        AgentLoop(OpenAiChatModel(client, config, "gsk"), ToolRegistry(listOf(tool)), { ToolPolicy.ALLOW }, { true }, store, AgentConfig(), ids = { "id${id++}" })

    @Test
    fun `a stream that drops before any tool call is retried and the partial text discarded`() = runTest {
        val (client, requests) = client(droppingText(text("Hel")), full(text("Hello") + text(" there") + stop))
        val store = Store()
        val events = loop(client, Touch(), store).events()

        assertEquals(2, requests())
        val retry = events.filterIsInstance<AgentEvent.Retrying>().single()
        assertTrue("connection dropped" in retry.reason.lowercase())
        // The partial "Hel" streamed, then Retrying told the UI to drop it; the saved reply is the retry's alone.
        assertTrue(events.indexOfFirst { it is AgentEvent.Retrying } > events.indexOfFirst { it is AgentEvent.TextDelta })
        assertEquals(listOf("Hello there"), store.messages.filter { it.role == Role.ASSISTANT }.map { it.text })
        assertEquals(Outcome.Completed, (events.last() as AgentEvent.Finished).outcome)
    }

    private val toolCall = chunk("""{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call2","type":"function","function":{"name":"touch","arguments":"{\"path\":\"a\"}"}}]},"finish_reason":"tool_calls"}]}""") + "data: [DONE]\n\n"

    @Test
    fun `a stream that drops after a tool call started is retried, and only the retry's call runs`() = runTest {
        val tool = Touch()
        val store = Store()
        val (client, requests) = client(dropping(text("Let me") + toolStart) { it is AgentEvent.ToolCallStarted }, full(toolCall), full(text("done") + stop))
        val events = loop(client, tool, store).events()

        // A half-streamed write_file on mobile data: the step is asked again instead of the run failing.
        assertEquals(3, requests())
        val retry = events.filterIsInstance<AgentEvent.Retrying>().single()
        assertTrue("connection dropped" in retry.reason.lowercase())
        // The dropped attempt's call never ran; the retry's ran once.
        assertEquals(1, tool.runs)
        assertEquals(listOf("call2"), store.messages.flatMap { it.toolCalls }.map { it.id })
        assertEquals(Outcome.Completed, (events.last() as AgentEvent.Finished).outcome)
    }

    @Test
    fun `drops are retried with the same bound as server errors`() = runTest {
        val (client, requests) = client(droppingText(text("a")))
        val events = loop(client, Touch(), Store()).events()

        assertEquals(AgentConfig().maxRetries + 1, requests())
        assertEquals(AgentConfig().maxRetries, events.count { it is AgentEvent.Retrying })
        assertIs<Outcome.Failed>((events.last() as AgentEvent.Finished).outcome)
    }

    private companion object {
        const val READER_TIMEOUT_MS = 30_000L
    }
}
