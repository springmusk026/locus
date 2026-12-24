package dev.locus.core.data.wire

import dev.locus.core.data.agent.RunNote
import dev.locus.core.data.agent.RunState
import dev.locus.core.data.di.NetworkModule
import dev.locus.core.data.network.ProviderHttpClients
import dev.locus.core.datastore.SecretStore
import dev.locus.core.model.AppSettings
import dev.locus.core.model.Part
import dev.locus.core.model.Role
import dev.locus.core.model.ToolPolicy
import dev.locus.core.testing.AppHttp
import dev.locus.core.testing.TestGraph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.Closeable
import java.io.File
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How long the app let one request wait, as OkHttp had it on the wire. Zero is no limit. */
internal class Timeouts(val connectMs: Int, val readMs: Int, val callMs: Long)

/**
 * A chat with a [WireServer], from the message sent to what the screen shows: the real runner, agent loop, credentials
 * and adapter ([TestGraph]) on the app's own OkHttp client (NetworkModule), timeouts included. Only the address is
 * swapped: a request for the provider's host goes to the server, and one for any other host fails.
 *
 * The runner is the layer that decides what the user sees: it words the retries the agent loop makes, drops the partial
 * text, runs the calls and saves the reply. Its clock is the test's, so the waits between retries take no time.
 */
internal class WireChat(private val test: TestScope, val format: WireFormat) : Closeable {
    val server = WireServer(format) { test.testScheduler.currentTime }
    val timeouts = CopyOnWriteArrayList<Timeouts>()

    /** How many of the next requests give up after [SHORT_READ_MS] without a byte, in place of the app's minutes. */
    val impatient = AtomicInteger(0)

    private val okHttp = NetworkModule.okHttpClient().newBuilder().addInterceptor { chain ->
        val url = chain.request().url
        check(url.host == java.net.URI(format.config.baseUrl).host) { "A test may not reach ${url.host}" }
        timeouts += Timeouts(chain.connectTimeoutMillis(), chain.readTimeoutMillis(), TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().timeoutNanos()))
        val here = chain.request().newBuilder().url(url.newBuilder().scheme("http").host("127.0.0.1").port(server.port).build()).build()
        (if (impatient.getAndDecrement() > 0) chain.withReadTimeout(SHORT_READ_MS, TimeUnit.MILLISECONDS) else chain).proceed(here)
    }.build()
    private val http = NetworkModule.httpClient(okHttp)

    val graph = TestGraph(
        test.backgroundScope,
        AppSettings(
            providers = listOf(format.config), defaultProviderId = format.config.id,
            autoTitle = false, suggestFollowUps = false, reflectAfterTasks = false,
            toolPolicies = mapOf("write_file" to ToolPolicy.ALLOW),
        ),
        appHttp = AppHttp(http) { secrets, settings -> ProviderHttpClients(http, okHttp, secrets, settings) },
    )

    private lateinit var chat: String

    /** Every text the screen showed streaming, and every progress note, in order. */
    val shown = CopyOnWriteArrayList<String>()
    val notes = CopyOnWriteArrayList<RunNote>()

    suspend fun open(vararg backupKeys: String) {
        graph.secrets.put(SecretStore.providerKey(format.config.id), KEY)
        if (backupKeys.isNotEmpty()) graph.secrets.put(SecretStore.providerBackupKeys(format.config.id), backupKeys.joinToString("\n"))
        graph.networkSwitches.available("wifi")
        chat = graph.conversations.create(format.config.id).id
        val runner = graph.runner
        test.backgroundScope.launch {
            runner.states.collect { all ->
                val state = all[chat] ?: return@collect
                if (state.streamingText.isNotEmpty() && state.streamingText != shown.lastOrNull()) shown += state.streamingText
                state.progressNote?.let { if (it != notes.lastOrNull()) notes += it }
            }
        }
        test.runCurrent()
    }

    fun send(text: String, vararg attachments: Part.Attachment) = graph.runner.send(chat, text, attachments.toList())

    fun stop() = graph.runner.cancel(chat)

    fun state(): RunState = graph.runner.states.value.getValue(chat)

    /** Waits until the run has made [requests] requests in all and is over. */
    suspend fun over(requests: Int): RunState =
        graph.runner.states.first { it[chat]?.running == false && server.requests.size >= requests }.getValue(chat)

    /** Waits until the screen shows [text] streaming. */
    suspend fun streaming(text: String) {
        graph.runner.states.first { it[chat]?.streamingText == text }
    }

    /** The replies saved in the chat, oldest first. */
    suspend fun replies(): List<String> = graph.conversations.history(chat).filter { it.role == Role.ASSISTANT }.map { it.text }

    suspend fun thoughts(): List<String> = graph.conversations.history(chat).flatMap { it.parts }.filterIsInstance<Part.Reasoning>().map { it.content }

    val note: File get() = File(graph.context.filesDir, "workspace/$NOTE")

    /** How often a tool ran or was tried. */
    val toolRuns: Int get() = graph.database.auditRows.size

    fun picture(): Part.Attachment {
        val file = File(graph.context.filesDir, "workspace/inbox/dot.png").apply { parentFile.mkdirs(); writeBytes(Base64.getDecoder().decode(PNG)) }
        return Part.Attachment("dot.png", "image/png", file.path, "inbox/dot.png", file.length())
    }

    /** The reply to a fault, as the model meant it: one call, run once, its file whole, and no text twice. */
    suspend fun assertSavedOnce() {
        assertEquals(1, toolRuns, "write_file ran")
        assertEquals(CONTENT, note.readText())
        assertEquals(listOf(SAVING.text, SAVED.text), replies())
        assertShownOnce()
    }

    /** What streamed was only ever the start of one of the replies: never two attempts' text after each other. */
    fun assertShownOnce() {
        val said = listOf(SAVING, SAVED, NEXT).map { it.text }
        assertEquals(emptyList(), shown.filter { text -> said.none { it.startsWith(text) } })
    }

    /** The chat goes on: a new message gets its answer, in one request the provider accepts, and leaves no error. */
    suspend fun assertNextMessageWorks() {
        val before = server.requests.size
        val replies = replies()
        server.answers += good(format, NEXT)
        send("And now?")
        val done = over(before + 1)
        assertEquals(null, done.error)
        assertEquals(replies + NEXT.text, replies())
        assertEquals(before + 1, server.requests.size)
        assertAccepted()
    }

    /** No request broke a rule of the provider's, and every answer was asked for. */
    fun assertAccepted() {
        assertEquals(emptyList(), server.refused.toList())
        assertTrue(server.answers.isEmpty(), "${server.answers.size} answers were never asked for")
    }

    override fun close() {
        server.close()
        http.close()
        okHttp.dispatcher.executorService.shutdown()
        okHttp.connectionPool.evictAll()
    }

    companion object {
        const val KEY = "key-one-of-the-test"
        const val SHORT_READ_MS = 100
        const val NOTE = "note.md"
        const val CONTENT = "first half, second half"

        /** The smallest PNG: one transparent pixel. */
        const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg=="

        /** The model saves a note and says so, with letters of two, three and four bytes. */
        val SAVING = Reply("Señor, I'm saving 日記 🎉 for you now.", THOUGHT, WireCall("call_1", "write_file", """{"path":"$NOTE","content":"$CONTENT"}"""))
        val SAVED = Reply("Your note is saved.")
        val NEXT = Reply("Here is the next answer.")

        fun good(format: WireFormat, reply: Reply): Answer = format.stream(reply).let { Answer(listOf(Step.Send(it.body + it.end), Step.End)) }

        /** Runs [body] once per format, each on its own virtual clock; a failure says which format it was. */
        fun eachFormat(body: suspend WireChat.() -> Unit) = WireFormat.all().forEach { format ->
            try {
                runTest { WireChat(this, format).use { it.body() } }
            } catch (e: Throwable) {
                throw AssertionError("${format.config.name}: ${e.message}", e)
            }
        }
    }
}

/**
 * What a server can do to a reply. [partial]: some of it has been on the screen by then. [dropped]: the user reads that
 * the connection dropped, or now and then (9 of 1,200 tries) that the reply was cut off: the HTTP client sometimes ends
 * the body without the error when it comes between two reads. Both are true, and both are tried again.
 */
internal enum class Fault(val partial: Boolean, val dropped: Boolean) {
    /** The connection is reset in the middle of the call's arguments. */
    RESET(true, true),

    /** The server's process dies there: the body just stops. */
    CLOSED(true, true),

    /** The provider reports an error there, after the 200. */
    ERROR_AFTER_200(true, false),

    /** Everything arrives, the whole call included, but not the event that says the reply is complete. */
    NO_END(true, false),

    /** 429, with how long to wait. */
    RATE_LIMITED(false, false),

    SERVER_ERROR(false, false),
    ;

    /** This fault instead of [reply]; a [partial] one waits for [seen]. */
    fun answer(format: WireFormat, reply: Reply, seen: CompletableDeferred<Unit>): Answer {
        val whole = format.stream(reply)
        // In the middle of the arguments: the half before has been sent, so a half call is there to run by mistake.
        val half = whole.body.substringBefore("second half")
        fun after(sent: String, vararg then: Step) = Answer(listOf(Step.Send(sent), Step.Wait(seen)) + then)
        return when (this) {
            RESET -> after(half, Step.Reset)
            CLOSED -> after(half, Step.Close)
            ERROR_AFTER_200 -> after(half.substringBeforeLast("\n\n") + "\n\n", Step.Send(format.streamError(MESSAGE)), Step.End)
            NO_END -> after(whole.body, Step.End)
            RATE_LIMITED -> format.error(429, MESSAGE, WAIT_SECONDS)
            SERVER_ERROR -> format.error(500, MESSAGE, null)
        }
    }

    companion object {
        const val MESSAGE = "The model is having a bad day."
        const val WAIT_SECONDS = 7
    }
}
