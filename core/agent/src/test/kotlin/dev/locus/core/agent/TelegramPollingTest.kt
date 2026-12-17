package dev.locus.core.agent

import dev.locus.core.agent.integrations.Telegram
import dev.locus.core.agent.integrations.TelegramPolling
import dev.locus.core.agent.integrations.TelegramRemote
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.content.OutgoingContent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The remote channel's poll loop (#563): handling a message changes exactly what the loop watches (the
 * first message makes the Telegram chat, "/off" switches remote mode off, a press answers an approval),
 * and that must never cancel the handling that caused it.
 */
class TelegramPollingTest {
    private val owner = 987654321L
    private val target = TelegramRemote.Target.of(Telegram.Target("123456789:AAH-dEf1234ghIkl_zyx57W2v1u123ew11", owner))!!
    private val now = 1_700_000_100L

    private fun message(id: Long, text: String) =
        """{"update_id":$id,"message":{"message_id":$id,"date":$now,"chat":{"id":$owner},"from":{"id":$owner},"text":"$text"}}"""

    private fun bot(seen: MutableList<HttpRequestData>, updates: () -> String) = HttpClient(
        MockEngine { req ->
            seen += req
            if (req.url.encodedPath.endsWith("getUpdates")) {
                respond("""{"ok":true,"result":${updates()}}""")
            } else {
                respond("""{"ok":true,"result":{"message_id":1}}""")
            }
        },
    )

    private fun sent(seen: List<HttpRequestData>) = seen.toList().filter { it.url.encodedPath.endsWith("sendMessage") }
        .map { Json.parseToJsonElement((it.body as OutgoingContent.ByteArrayContent).bytes().decodeToString()).jsonObject["text"]!!.jsonPrimitive.content }

    /** A host whose task runs [task]; remote mode is on. */
    private class Host(val task: suspend (String) -> String) : TelegramRemote.Host {
        override suspend fun remote() = true to (1_700_000_100L - 60) * 1000
        override fun answer(callId: String, approve: Boolean) = false
        override suspend fun task(text: String) = task.invoke(text)
        override suspend fun turnOff() = Unit
        override fun now() = 1_700_000_100_000L
    }

    @Test
    fun `the first remote message, which makes the Telegram chat, is handled to the end`() = runTest {
        val seen = Collections.synchronizedList(mutableListOf<HttpRequestData>())
        var updates = "[${message(7, "check my inbox")}]"
        // What the loop watches: the remote settings. Starting the first task writes the new chat's id there.
        val settings = MutableStateFlow(0)
        val inbox = TelegramRemote.MemoryInbox()
        val channel = TelegramRemote.Channel(
            bot(seen) { updates },
            // The write, then a suspension (starting the task), as in the app: the loop sees the change meanwhile.
            Host { settings.value++; yield(); "Working on it in Locus." },
            pause = {},
            inbox = inbox,
        )
        var polls = 0
        val twice = CompletableDeferred<Unit>()
        val loop = launch {
            TelegramPolling.run(settings, needed = { polls < 2 }, target = { target }) { t ->
                polls++
                channel.poll(t, timeoutS = 0)
                updates = "[]"
                if (polls == 2) twice.complete(Unit)
            }
        }
        twice.await()
        loop.cancelAndJoin()
        assertEquals(TelegramRemote.InboxState.DONE, inbox.entries.single().state)
        assertEquals(listOf("Working on it in Locus."), sent(seen))
    }

    @Test
    fun `a message whose handling was stopped in this process is reported on the next poll, not left hanging`() = runTest {
        val seen = Collections.synchronizedList(mutableListOf<HttpRequestData>())
        var updates = "[${message(7, "deploy it")}]"
        val started = CompletableDeferred<Unit>()
        var stall = true
        val inbox = TelegramRemote.MemoryInbox()
        val channel = TelegramRemote.Channel(
            bot(seen) { updates },
            Host { if (stall) { started.complete(Unit); awaitCancellation() } else "Working on it." },
            pause = {},
            inbox = inbox,
        )
        val first = launch { channel.poll(target, timeoutS = 0) }
        started.await()
        first.cancelAndJoin()
        assertEquals(TelegramRemote.InboxState.RUNNING, inbox.entries.single().state)

        stall = false
        updates = "[]"
        channel.poll(target, timeoutS = 0)
        // The task may have started, so it isn't run again; the user is told instead of hearing nothing.
        assertEquals(TelegramRemote.InboxState.DONE, inbox.entries.single().state)
        assertTrue(sent(seen).single().contains("didn't try again"))
    }

    @Test
    fun `after an error, a change ends the wait at once instead of after the back-off`() = runTest {
        val changes = MutableStateFlow(0)
        val times = mutableListOf<Long>()
        val second = CompletableDeferred<Unit>()
        val loop = launch {
            TelegramPolling.run(changes, needed = { times.size < 2 }, target = { target }) {
                times += testScheduler.currentTime
                if (times.size == 1) error("network down") else second.complete(Unit)
            }
        }
        testScheduler.advanceTimeBy(500)
        testScheduler.runCurrent()
        // An approval is offered meanwhile: its buttons must not wait out the back-off.
        changes.value++
        second.await()
        loop.cancelAndJoin()
        assertTrue(times[1] < TelegramPolling.MIN_BACKOFF_MS, "polled again at ${times[1]} ms")
    }

    @Test
    fun `a refused token stops polling until something changes`() = runTest {
        val changes = MutableStateFlow(0)
        var polls = 0
        val loop = launch {
            TelegramPolling.run(changes, needed = { true }, target = { target }) {
                polls++
                if (polls == 1) throw Telegram.Failure(401, "Unauthorized", "Telegram refused the token")
                // A long poll takes a while.
                kotlinx.coroutines.delay(25_000)
            }
        }
        testScheduler.advanceTimeBy(10 * TelegramPolling.MAX_BACKOFF_MS)
        testScheduler.runCurrent()
        assertEquals(1, polls)
        // The user saves a new token: the settings change, and polling starts again.
        changes.value++
        testScheduler.runCurrent()
        assertTrue(polls > 1)
        loop.cancelAndJoin()
    }
}
