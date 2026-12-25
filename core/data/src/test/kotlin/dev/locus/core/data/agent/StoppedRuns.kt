package dev.locus.core.data.agent

import dev.locus.core.model.AppSettings
import dev.locus.core.model.Message
import dev.locus.core.model.NoFollowFiles
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.ScriptedProvider
import dev.locus.core.testing.Steps
import dev.locus.core.testing.Stop
import dev.locus.core.testing.TestDisk
import dev.locus.core.testing.TestProcess
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * One attempt of a run that is stopped at a write: the processes it goes through (each on what the last one left), the
 * model that answers it, and the checks that hold after any stop. Used by the tests that stop runs, queued messages and
 * deletes at every step (docs/TESTING.md, "Stopped at every step").
 */
internal class StoppedRuns(private val test: TestScope, private val steps: Steps) : AutoCloseable {
    private val processes = mutableListOf<TestProcess>()
    private val folders = mutableListOf(Files.createTempDirectory("locus-stopped").toFile())

    /** How often each workspace file was written, over all processes: a tool call that ran twice shows here. */
    val written = ConcurrentHashMap<String, Int>()

    /** Told each request to the model, before it is answered. */
    @Volatile var onRequest: (String) -> Unit = {}

    /** The process running now. */
    val now: TestProcess get() = processes.last()
    val runner: AgentRunner get() = now.graph.runner

    /** What the app does beside the runner as a process starts, on its application scope. */
    var atStart: suspend (TestProcess) -> Unit = {}

    init {
        start(TestDisk(folders.first(), SETTINGS), steps)
    }

    private fun start(disk: TestDisk, steps: Steps) {
        processes += TestProcess(disk, test.testScheduler, steps)
        NoFollowFiles.opener = steps.opener { path -> written.merge(path.fileName.toString(), 1, Int::plus) }
        now.graph.http = { request ->
            val asked = (request.body as TextContent).text
            onRequest(asked)
            respond(answer(asked), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/event-stream"))
        }
    }

    /**
     * The process dies, if it hasn't yet, and the app starts again on what it left, as `LocusApplication` starts it: the
     * runner is built (its recovery first closes open task records, reads the queue back, answers cut-off calls and offers
     * Continue), and ten seconds later the temporary chats and leftover helpers are swept.
     */
    suspend fun restart(steps: Steps = Steps()) {
        checkWrites()
        val disk = now.end().also { folders += it.root }
        start(disk, steps)
        steps.arm()
        now.scope.launch { atStart(now) }
        settle()
        delay(SWEEP_DELAY_MS)
        // Not waited for: the process may die in it.
        now.scope.launch { now.graph.temporaryChats.sweep() }
        settle()
    }

    /** [block] on the application scope's dispatcher. Hangs in a dead process. */
    suspend fun <T> inApp(block: suspend () -> T): T = withContext(now.scope.coroutineContext) { block() }

    /**
     * Until no run is left and what ends launched is done, or the process died. In virtual time; only a run that is still
     * going after [QUICK_LOOKS] looks may be waiting for a real thread, and gets real time for it, up to [NEVER_ENDS].
     */
    suspend fun settle() {
        val runner = runner
        delay(1)
        val began = TimeSource.Monotonic.markNow()
        var looks = 0
        while (now.steps.alive && runner.activeCount > 0) {
            assertTrue(began.elapsedNow() < NEVER_ENDS, "a run never ends; stopped at ${now.steps.stopped}")
            if (looks++ >= QUICK_LOOKS) withContext(Dispatchers.Default) { delay(1) }
            delay(5)
        }
        delay(1_000)
        now.steps.catchUp()
    }

    suspend fun history(chat: String): List<Message> = now.graph.conversations.history(chat)

    fun state(chat: String): RunState = runner.states.value[chat] ?: RunState()

    /** Every write of the process went through the steps, and nothing it started died of an error the test didn't cause. */
    fun checkWrites() {
        assertEquals(emptyList(), now.problems)
        if (now.steps.stopped == null) assertEquals(emptyList(), now.escaped.map { it.toString() })
    }

    /** What holds for [chat] whenever nothing runs, however the last run ended: [sent] are the user's messages. */
    suspend fun checkChat(chat: String, sent: List<String>, stop: Steps = steps) {
        val history = history(chat)
        val shown = history.joinToString { m -> "${m.role}:${m.userText.ifEmpty { m.text }}${m.toolCalls.map { it.id }}${m.toolResults.map { it.callId to it.content.take(60) }}" }
            .plus(state(chat).error?.let { ", error: $it" }.orEmpty()).plus(now.escaped.joinToString("") { ", escaped: ${it.stackTraceToString().take(600)}" })
        val state = state(chat)
        assertFalse(state.running, "still shown running: $shown")
        // A failed write of a task's end isn't tried again; the next start closes the record (as interrupted).
        val leftOpen = stop.how == Stop.FAILED && stop.stopped == "TaskRunDao.finish" && now.steps === stop
        if (!leftOpen) assertEquals(null, now.stored.taskRunDao.all(chat).firstOrNull { it.endedAt == null }, "a task record is still open")

        val texts = history.filter { it.role == Role.USER }.map { it.userText }
        assertEquals(sent, (texts + state.queued.map { it.text }).filter { it in sent }, "each message once, in order: $shown")
        assertEquals(history.size, now.stored.messageDao.tree(chat).size, "a message is on another branch: $shown")

        val calls = history.flatMap { it.toolCalls }.map { it.id }
        val results = history.flatMap { it.toolResults }
        assertEquals(calls, results.map { it.callId }, "each call answered once: $shown")
        results.forEach { r ->
            val times = written[FILES.getValue(r.callId)] ?: 0
            when {
                !r.isError -> assertEquals(1, times, "${r.callId} says it ran: $shown")
                r.content.startsWith("Not run") -> assertEquals(0, times, "${r.callId} says it didn't run: $shown")
                "It did run" in r.content -> assertEquals(1, times, "${r.callId} says it did run: $shown")
            }
        }
        written.forEach { (file, times) -> assertTrue(times <= 1, "$file was written $times times: $shown") }
        // A call whose file was written is in the chat: the agent isn't left to do it again unknowingly.
        FILES.filterValues(written::containsKey).keys.forEach { assertTrue(it in calls, "$it ran and the chat doesn't say so: $shown") }
    }

    override fun close() {
        NoFollowFiles.opener = dev.locus.core.model.JvmNoFollowOpener
        processes.forEach { if (it.steps.alive) folders += it.end().root }
        processes.forEach { it.close() }
        folders.forEach { it.deleteRecursively() }
    }

    companion object {
        /**
         * Real time one attempt may take before it counts as hanging. They take milliseconds, but the first one in a
         * process on a busy machine took over 30 seconds.
         */
        val HANGS = 2.minutes

        /** `LocusApplication.TEMPORARY_SWEEP_DELAY_MS`. */
        const val SWEEP_DELAY_MS = 10_000L

        /** Real time one run may take before it counts as stuck: less than [HANGS], so the failure says where it was stopped. */
        private val NEVER_ENDS = 20.seconds

        /** Looks at a run that is still going, 5 ms of virtual time apart, before real time passes between them. */
        private const val QUICK_LOOKS = 200

        val SETTINGS = AppSettings(
            providers = listOf(ScriptedProvider.config), defaultProviderId = ScriptedProvider.config.id,
            autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
            toolPolicies = mapOf("write_file" to ToolPolicy.ALLOW),
        )

        /** The file each scripted call writes. */
        val FILES = mapOf("call_1" to "one.md", "call_2" to "two.md", "call_3" to "three.md")

        const val DONE = "All three are written."

        /**
         * The model: two calls together, then one, then [DONE]. It goes by the chat it is sent, so it carries on from
         * wherever a stopped run got to, and never asks for a call a second time.
         */
        fun answer(request: String): String = when {
            "call_1" !in request -> calls("call_1", "call_2")
            "call_3" !in request -> calls("call_3")
            else -> ScriptedProvider.text(DONE)
        }

        private fun calls(vararg ids: String): String {
            val body = buildJsonObject {
                putJsonArray("choices") {
                    addJsonObject {
                        putJsonObject("delta") {
                            putJsonArray("tool_calls") {
                                ids.forEachIndexed { i, id ->
                                    addJsonObject {
                                        put("index", i)
                                        put("id", id)
                                        putJsonObject("function") {
                                            put("name", "write_file")
                                            put("arguments", JsonObject(mapOf("path" to JsonPrimitive(FILES.getValue(id)), "content" to JsonPrimitive("written by $id"))).toString())
                                        }
                                    }
                                }
                            }
                        }
                        put("finish_reason", "tool_calls")
                    }
                }
            }
            return "data: $body\n\ndata: [DONE]\n\n"
        }
    }
}
