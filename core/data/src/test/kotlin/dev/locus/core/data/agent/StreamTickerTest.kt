package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals

/**
 * The stream ticker ([flushHeld]): it publishes the tail of a burst an interval after it was held back, and
 * otherwise sleeps. Before, it woke every 66 ms for the whole turn: about 150 times during a 10 s tool run.
 */
class StreamTickerTest {
    @Test
    fun `a long tool run with nothing held back wakes the ticker zero times`() = runTest {
        val held = Channel<Unit>(Channel.CONFLATED)
        var flushes = 0
        val ticker = launch { flushHeld(held, intervalMs = 66) { flushes++ } }
        // A 10 s tool call: no text streams, nothing is held back.
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(0, flushes)
        ticker.cancel()
    }

    @Test
    fun `held text is flushed one interval later, once however often it was held`() = runTest {
        val held = Channel<Unit>(Channel.CONFLATED)
        var flushes = 0
        val ticker = launch { flushHeld(held, intervalMs = 66) { flushes++ } }
        runCurrent()
        repeat(5) { held.trySend(Unit) }
        advanceTimeBy(65)
        runCurrent()
        assertEquals(0, flushes)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, flushes)
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, flushes)
        ticker.cancel()
    }

    @Test
    fun `in a chat, the tail of a burst shows while the stream pauses`() = runTest {
        val settings = AppSettings(
            providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
            autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        )
        val g = TestGraph(backgroundScope, settings)
        val body = ByteChannel()
        g.http = { request ->
            if (request.url.host == "llm.test") respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            else respond("", HttpStatusCode.NotFound)
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        val runner = g.runner
        runCurrent()

        runner.send(chat, "hi")
        // Two deltas at once: the first shows at once, the second is held back for the interval.
        body.writeStringUtf8("data: {\"choices\":[{\"delta\":{\"content\":\"Hel\"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"lo\"}}]}\n\n")
        body.flush()
        // The stream then pauses: the ticker shows the rest without waiting for another token.
        runner.states.first { it[chat]?.streamingText == "Hello" }

        body.writeStringUtf8("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n")
        body.flush()
        body.close()
        runner.states.first { it[chat]?.running == false }
        assertEquals("Hello", g.conversations.history(chat).last().text)
    }
}
