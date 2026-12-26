package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.TokenUsage
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestGraph
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Nothing queued is lost or reordered while Locus starts (#857): a message queued before the saved queue was read
 * back keeps the saved messages, before it, in memory and on disk, also when the process dies before startup got that
 * far; and messages sent while startup recovery runs (or while a turn's summary is written first) land in the order
 * they were sent, after the saved ones.
 */
class StartupOrderTest {
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
    )

    private val dir: File = Files.createTempDirectory("queued").toFile()
    private val roots = mutableListOf<File>()
    private val reports = mutableListOf<String>()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
        roots.forEach { it.deleteRecursively() }
    }

    private fun queue() = MessageQueue(dir, report = { title, _ -> reports += title })

    private fun saved(chat: String): List<String> = MessageQueue(dir, writer = {}).also { it.load() }.get(chat).map { it.text }

    private fun TestGraph.answerAll() {
        http = { request ->
            if (request.url.host == "llm.test") respond(ScriptedProvider.text("Done."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            else respond("", HttpStatusCode.NotFound)
        }
    }

    private fun TestGraph.queueDir() = File(context.noBackupFilesDir, "queued")

    /** The queue saved for [chat] on [dir], once the runner's writer thread has saved [expected] (it writes on its own thread). */
    private suspend fun savedOnDisk(dir: File, chat: String, expected: List<String>): List<String> {
        // A reader that never writes: loading rewrites what it read, which could land over the runner's newer write.
        val read = { MessageQueue(dir, writer = {}).also { it.load() }.get(chat).map { it.text } }
        // What was read last, not read once more: the writer may be replacing the file, which can then look gone.
        var last = read()
        withContext(Dispatchers.Default) {
            withTimeoutOrNull(10_000) {
                while (last != expected) {
                    delay(10)
                    last = read()
                }
            }
        }
        return last
    }

    /** The user's words in [chat], in the order they're stored on the branch shown. */
    private suspend fun TestGraph.sent(chat: String) = conversations.history(chat).filter { it.role == Role.USER }.map { it.userText }

    private suspend fun TestScope.idle(runner: AgentRunner, chat: String) {
        runCurrent()
        runner.states.first { it[chat]?.running != true }
        while (runner.activeCount > 0) delay(5)
        runCurrent()
    }

    @Test
    fun `writes before the saved queue is read never lose it`() {
        // What the dead process left: a queue in one chat, one that's discarded next, and an unreadable file.
        val before = queue()
        val old = before.add("chat", "saved first")
        before.add("dropped", "discarded before load")
        dir.resolve("broken.json").writeText("[{\"id\":\"a\",\"te")

        val q = queue()
        val new = q.add("chat", "sent while starting")
        q.clear("dropped")
        q.add("broken", "also sent while starting")

        // On disk at once, saved first, and so after a second death before load.
        assertEquals(listOf("saved first", "sent while starting"), saved("chat"))
        assertEquals(emptyList<String>(), saved("dropped"))
        assertEquals("[{\"id\":\"a\",\"te", dir.resolve("broken.json.corrupt").readText(), "set aside, never written over")

        assertEquals(setOf("chat"), q.load())
        assertEquals(listOf(old.id, new.id), q.get("chat").map { it.id })
        assertEquals(listOf("also sent while starting"), q.get("broken").map { it.text })
        assertFalse(q.has("dropped"))
        // The saved one, cancelled once it showed, stays cancelled: a later load doesn't read the old file again.
        assertTrue(q.remove("chat", old.id))
        q.load()
        assertEquals(listOf(new.id), q.get("chat").map { it.id })
        assertEquals(listOf("sent while starting"), saved("chat"))
    }

    @Test
    fun `a saved queue and messages sent while Locus starts all go, saved first, in the order sent`() = runTest {
        for (count in 2..3) {
            val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler)).also { it.answerAll() }
            val chat = g.conversations.create(ScriptedProvider.config.id).id
            MessageQueue(g.queueDir()).add(chat, "saved before")
            val gate = CompletableDeferred<Unit>()
            val runner = g.runner
            runner.beforeRecovery = { gate.await() }

            val texts = (1..count).map { "sent $it" }
            texts.forEach { runner.send(chat, it) }
            runCurrent()
            // The first one waits for recovery holding the chat; the others are queued behind it, after the saved one.
            val waiting = listOf("saved before") + texts.drop(1)
            assertEquals(waiting, savedOnDisk(g.queueDir(), chat, waiting))

            gate.complete(Unit)
            idle(runner, chat)

            assertEquals(listOf("saved before") + texts, g.sent(chat), "with $count sent")
            assertTrue(runner.states.value.getValue(chat).queued.isEmpty())
        }
    }

    /**
     * The first message's run holds the chat while recovery is held, so that message is in memory only (it was before
     * this change too): only what's queued behind it is on disk to survive the process.
     */
    @Test
    fun `a message queued while Locus starts survives the process dying before it read the queue, with the saved one first`() = runTest {
        val root = Files.createTempDirectory("locus-restart").toFile().also { roots += it }
        val first = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        val g = TestGraph(first, settings, root = root).also { it.answerAll() }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        MessageQueue(g.queueDir()).add(chat, "saved before")
        g.runner.beforeRecovery = { CompletableDeferred<Unit>().await() }
        g.runner.send(chat, "sent 1")
        g.runner.send(chat, "sent 2")
        runCurrent()
        assertEquals(listOf("saved before", "sent 2"), savedOnDisk(g.queueDir(), chat, listOf("saved before", "sent 2")))
        first.cancel()
        runCurrent()

        val again = TestGraph(backgroundScope, settings, root = root, database = g.database).also { it.answerAll() }
        val runner = again.runner
        runCurrent()

        assertEquals(listOf("saved before", "sent 2"), runner.states.value.getValue(chat).queued.map { it.text })
    }

    @Test
    fun `a message sent while a turn's summary is written goes after the one that started it`() = runTest {
        val g = TestGraph(backgroundScope, settings, dispatcher = StandardTestDispatcher(testScheduler))
        val summarised = CompletableDeferred<Unit>()
        var asked = 0
        g.http = { request ->
            if (request.url.host != "llm.test") {
                respond("", HttpStatusCode.NotFound)
            } else {
                // The first request is the summary before the turn: it takes its time (and is long enough to count as one).
                val summary = synchronized(this@StartupOrderTest) { asked++ } == 0
                if (summary) summarised.await()
                respond(ScriptedProvider.text(if (summary) "The user plans a three-day spring trip. Day 1 is by the lakeside. ".repeat(5) else "Noted."), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
            }
        }
        val chat = g.conversations.create(ScriptedProvider.config.id).id
        // The last reply used 95% of the window, so the next send summarises first.
        listOf("plan a trip", "three days?", "yes, in spring", "Day 1: lakeside…").forEachIndexed { i, text ->
            val usage = if (i == 3) TokenUsage(input = 95_000, output = 100) else null
            g.conversations.append(Message("m$i", chat, if (i % 2 == 0) Role.USER else Role.ASSISTANT, listOf(Part.Text(text)), i + 1L, usage = usage))
        }
        val runner = g.runner
        runCurrent()

        runner.send(chat, "and day 2?")
        runCurrent()
        runner.send(chat, "and day 3?")
        runner.send(chat, "and day 4?")
        runCurrent()
        summarised.complete(Unit)
        idle(runner, chat)

        // The summary was written first, before any of them.
        val history = g.conversations.history(chat)
        val checkpoint = history.indexOfFirst { m -> m.parts.any { it is Part.Checkpoint } }
        assertTrue(checkpoint >= 0, "a checkpoint was stored")
        assertTrue(history.drop(checkpoint).count { it.role == Role.USER && it.userText.startsWith("and day") } == 3)
        val typed = g.sent(chat).filter { it.startsWith("and day") }
        assertEquals(listOf("and day 2?", "and day 3?", "and day 4?"), typed)
    }
}
