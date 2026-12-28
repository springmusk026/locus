package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.ModelRef
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.TestDisk
import dev.locus.core.testing.TestProcess
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.close
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A reply that stops, or is started over, half-written (docs/design/half-replies.md): its text stays on the screen, also
 * after Android killed Locus, and nowhere else. The real runner and agent loop, a provider whose stream stops where the
 * test says, and processes that die without a `finally` ([TestProcess]).
 */
class HalfReplyRunTest {
    private val backup = ScriptedProvider.config.copy(id = "backup", name = "Backup", model = "backup-model")
    private val settings = AppSettings(
        providers = listOf(ScriptedProvider.config, backup), defaultProviderId = ScriptedProvider.config.id,
        autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
        toolPolicies = mapOf("write_file" to ToolPolicy.ALLOW),
    )

    private val folders = mutableListOf<File>()
    private val processes = mutableListOf<TestProcess>()

    @After
    fun cleanUp() {
        processes.forEach { if (it.steps.alive) folders += it.end().root }
        processes.forEach { it.close() }
        folders.forEach { it.deleteRecursively() }
    }

    /** One answer of the provider: [text] streams, then the stream waits for [then]; null: it says nothing more. */
    private class Half(val text: String, val then: CompletableDeferred<Unit>? = null)

    private inner class App(private val test: TestScope, disk: TestDisk) {
        val process = TestProcess(disk, test.testScheduler).also { processes += it }
        val graph = process.graph
        val runner get() = graph.runner
        val answers = ArrayDeque<Any>()
        val asked = CopyOnWriteArrayList<String>()

        init {
            graph.http = { request ->
                asked += (request.body as TextContent).text
                val sse = headersOf(HttpHeaders.ContentType, "text/event-stream")
                when (val next = answers.removeFirst()) {
                    is Half -> {
                        val body = ByteChannel()
                        body.writeStringUtf8("data: {\"choices\":[{\"delta\":{\"content\":\"${next.text}\"}}]}\n\n")
                        body.flush()
                        next.then?.invokeOnCompletion { body.close(IOException("reset")) }
                        respond(body, HttpStatusCode.OK, sse)
                    }
                    is HttpStatusCode -> respond("""{"error":{"message":"no"}}""", next, headersOf(HttpHeaders.ContentType, "application/json"))
                    else -> respond(next as String, HttpStatusCode.OK, sse)
                }
            }
        }

        suspend fun <T> inApp(block: suspend () -> T): T = withContext(process.scope.coroutineContext) { block() }

        suspend fun chat(temporary: Boolean = false): String = inApp { graph.conversations.create(ScriptedProvider.config.id, temporary = temporary).id }.also {
            runner
            delay(100)
        }

        fun state(chat: String) = runner.states.value[chat] ?: RunState()

        suspend fun streaming(chat: String, text: String) = runner.states.first { it[chat]?.streamingText == text }.getValue(chat)

        suspend fun over(chat: String): RunState {
            runner.states.first { it[chat]?.running == false }
            delay(1_000)
            return state(chat)
        }

        fun file(chat: String) = File(graph.context.noBackupFilesDir, "${HalfReplies.DIR}/$chat.json")

        suspend fun replies(chat: String) = graph.conversations.history(chat).filter { it.role == Role.ASSISTANT }.map { it.text }

        /** Android kills the process; the app starts again on what it left. */
        suspend fun killed(): App = App(test, process.end()).also {
            it.runner
            delay(1_000)
        }
    }

    private fun run(settings: AppSettings = this.settings, body: suspend App.() -> Unit) = runTest {
        App(this, TestDisk(Files.createTempDirectory("locus-half-run").toFile().also { folders += it }, settings)).body()
    }

    @Test
    fun `Stop keeps the text on the screen, and nothing else has it`() = run {
        val chat = chat()
        answers.addAll(listOf(Half(HALF), ScriptedProvider.text(WHOLE)))
        runner.send(chat, "Why?")
        streaming(chat, HALF)
        runner.cancel(chat)

        val stopped = over(chat)
        val last = graph.conversations.history(chat).last()
        assertEquals(HalfReply(HALF, last.id), stopped.half)
        assertEquals("", stopped.streamingText)
        assertTrue(HALF in file(chat).readText())
        assertEquals(emptyList(), replies(chat))
        assertEquals(emptyList(), graph.conversations.search("backwards"))

        runner.send(chat, "Shorter, please")
        assertEquals(null, over(chat).half)
        assertEquals(listOf(WHOLE), replies(chat))
        assertFalse(file(chat).exists())
        assertFalse(asked.any { HALF in it }, "it went to the model")
    }

    @Test
    fun `killed while it streams, the text is back after the restart until the reply is written again`() = run {
        val chat = chat()
        answers += Half(HALF)
        runner.send(chat, "Why?")
        streaming(chat, HALF)
        assertFalse(file(chat).exists(), "written the moment it streamed")
        delay(HalfReplies.SAVE_EVERY_MS + 1)

        val next = killed()
        val back = next.state(chat)
        assertTrue(back.interrupted, "Continue isn't offered")
        assertEquals(HALF, back.half?.text)
        assertFalse(back.half!!.replaced)
        assertEquals(emptyList(), next.replies(chat))

        val reset = CompletableDeferred<Unit>()
        next.answers.addAll(listOf(Half("Other words", reset), ScriptedProvider.text(WHOLE)))
        next.runner.resume(chat)
        assertEquals(HALF to true, next.streaming(chat, "Other words").half?.let { it.text to it.replaced })
        reset.complete(Unit)
        assertNull(next.over(chat).half)
        assertEquals(listOf(WHOLE), next.replies(chat))
        assertFalse(next.file(chat).exists())
        assertFalse(next.asked.any { HALF in it }, "it went to the model")
        assertNull(next.killed().state(chat).half)
    }

    @Test
    fun `a retry keeps what was there, and an error that stays keeps the longest`() = run {
        val chat = chat()
        val reset = CompletableDeferred<Unit>()
        answers.addAll(listOf(Half(HALF, reset), Half("Night"), HttpStatusCode.Unauthorized))
        runner.send(chat, "Why?")
        streaming(chat, HALF)
        assertNull(state(chat).half, "nothing is replaced yet")
        reset.complete(Unit)
        val again = streaming(chat, "Night")
        assertEquals(HALF to true, again.half?.let { it.text to it.replaced })
        runner.cancel(chat)
        assertEquals(HALF to false, over(chat).half?.let { it.text to it.replaced })

        runner.resume(chat)
        val failed = over(chat)
        assertNotNull(failed.error)
        assertEquals(HALF to false, failed.half?.let { it.text to it.replaced })
    }

    @Test
    fun `a switch to a backup model keeps what was there until the backup's reply is in the chat`() =
        run(settings.copy(fallbackModels = listOf(ModelRef(backup.id, backup.model)))) {
            val chat = chat()
            val reset = CompletableDeferred<Unit>()
            answers.addAll(listOf(Half(HALF, reset), HttpStatusCode.Unauthorized, Half("The backup")))
            runner.send(chat, "Why?")
            streaming(chat, HALF)
            reset.complete(Unit)
            val onBackup = streaming(chat, "The backup")
            assertTrue(onBackup.fellBack)
            assertEquals(HALF to true, onBackup.half?.let { it.text to it.replaced })
            runner.cancel(chat)
            assertEquals(HALF to false, over(chat).half?.let { it.text to it.replaced })
        }

    @Test
    fun `in a later step only that step's text is kept, after the results it follows`() = run {
        val chat = chat()
        answers.addAll(listOf(ScriptedProvider.toolCall("call_1", "write_file", """{"path":"a.md","content":"x"}"""), Half(HALF)))
        runner.send(chat, "Write it down")
        streaming(chat, HALF)
        delay(HalfReplies.SAVE_EVERY_MS + 1)
        val next = killed()
        val last = next.graph.conversations.history(chat).last()
        assertEquals(Role.TOOL, last.role)
        assertEquals(HalfReply(HALF, last.id), next.state(chat).half)
    }

    @Test
    fun `a temporary chat's text is never written`() = run {
        val chat = chat(temporary = true)
        answers += Half(HALF)
        runner.send(chat, "Why?")
        streaming(chat, HALF)
        delay(2 * HalfReplies.SAVE_EVERY_MS)
        runner.cancel(chat)
        assertEquals(HALF, over(chat).half?.text)
        assertFalse(file(chat).parentFile.exists())
    }

    @Test
    fun `deleting the chat while it streams takes the text along`() = run {
        val chat = chat()
        answers += Half(HALF)
        runner.send(chat, "Why?")
        streaming(chat, HALF)
        delay(HalfReplies.SAVE_EVERY_MS + 1)
        assertTrue(file(chat).exists())
        inApp { graph.chatDeleter().delete(chat, external = false) }
        delay(HalfReplies.SAVE_EVERY_MS * 2)
        assertNull(runner.states.value[chat])
        assertEquals(emptyList(), file(chat).parentFile.list()?.toList())
    }

    @Test
    fun `a regenerated reply that is stopped leaves the old one, and no text beside it`() = run {
        val chat = chat()
        answers.addAll(listOf(ScriptedProvider.text(WHOLE), Half(HALF)))
        runner.send(chat, "Why?")
        over(chat)
        assertTrue(runner.regenerate(chat, graph.conversations.history(chat).first().id))
        streaming(chat, HALF)
        runner.cancel(chat)
        assertNull(over(chat).half)
        assertEquals(listOf(WHOLE), replies(chat))
        assertFalse(file(chat).exists())
    }

    @Test
    fun `asking again without getting further keeps the text that was there`() = run {
        val chat = chat()
        answers.addAll(listOf(Half(HALF), HttpStatusCode.Unauthorized))
        runner.send(chat, "Why?")
        streaming(chat, HALF)
        runner.cancel(chat)
        over(chat)
        assertTrue(runner.regenerate(chat, graph.conversations.history(chat).first().id))
        val failed = over(chat)
        assertNotNull(failed.error)
        assertEquals(HALF to false, failed.half?.let { it.text to it.replaced })
        assertTrue(HALF in file(chat).readText())
    }

    @Test
    fun `an answer with only reasoning doesn't take the earlier text along`() = run {
        val chat = chat()
        val reset = CompletableDeferred<Unit>()
        val onlyThought = "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"Hm\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"
        answers.addAll(listOf(Half(HALF, reset), onlyThought, onlyThought))
        runner.send(chat, "Why?")
        streaming(chat, HALF)
        reset.complete(Unit)
        val failed = over(chat)
        assertNotNull(failed.error)
        val last = graph.conversations.history(chat).last()
        assertEquals(Role.ASSISTANT, last.role, "the reasoning wasn't stored, so this tests nothing")
        assertEquals(HalfReply(HALF, last.id), failed.half)
        assertEquals(failed.half, killed().state(chat).half)
    }

    @Test
    fun `the first model's unfinished answer isn't said to be replaced by the chat's own`() = run {
        val chat = chat()
        val reset = CompletableDeferred<Unit>()
        // Its retry is refused, so the comparison ends there and the chat's own model answers.
        answers.addAll(listOf(Half(HALF, reset), HttpStatusCode.Unauthorized, Half("Its own")))
        assertTrue(runner.sendCompare(chat, "Why?", other = ModelRef(backup.id, backup.model)))
        streaming(chat, HALF)
        reset.complete(Unit)
        assertNull(streaming(chat, "Its own").half)
        runner.cancel(chat)
        assertEquals("Its own", over(chat).half?.text)
    }

    private companion object {
        const val HALF = "It runs backwards because the"
        const val WHOLE = "The clock was set wrong."
    }
}
