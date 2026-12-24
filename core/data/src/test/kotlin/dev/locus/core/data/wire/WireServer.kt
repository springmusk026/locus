package dev.locus.core.data.wire

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** One request as it arrived. [connection] counts the server's connections from 1; [at] is the test's clock. */
internal class WireRequest(val method: String, val path: String, private val headers: Map<String, String>, val body: String, val connection: Int, val at: Long) {
    val json: JsonObject by lazy { Json.parseToJsonElement(body).jsonObject }

    fun header(name: String): String? = headers[name.lowercase()]
}

/** What the server does next with an answer. */
internal sealed interface Step {
    /** [bytes] as HTTP chunks of [size]: OkHttp hands on at most one chunk per read, so each is read by itself. */
    class Send(val bytes: ByteArray, val size: Int = bytes.size) : Step {
        constructor(text: String) : this(text.toByteArray())
    }

    /** Nothing until [gate] opens. */
    class Wait(val gate: CompletableDeferred<Unit>) : Step

    /** Nothing more, ever: [hungUp] completes once the app closes the connection. */
    class Silence(val hungUp: CompletableDeferred<Unit> = CompletableDeferred()) : Step

    /** The body ends as it should, and the connection stays open for the next request. */
    data object End : Step

    /** The connection is reset (RST), as when a phone or a gateway drops it. */
    data object Reset : Step

    /** The connection closes without the body's last chunk, as when a server process dies. */
    data object Close : Step

    /** The body ends as it should, then the server closes the idle connection without a word; [closed] completes then. */
    class EndAndHangUp(val closed: CompletableDeferred<Unit>) : Step
}

/** An answer: [before] it even starts, its [status] and [headers], then its body's [steps]. */
internal class Answer(
    val steps: List<Step>,
    val status: Int = 200,
    val headers: Map<String, String> = mapOf("Content-Type" to "text/event-stream"),
    val before: List<Step> = emptyList(),
)

/**
 * A model provider on a free loopback port that does as it is told: each POST gets the next of [answers], after
 * [WireFormat.problems] has read it as the real provider would (a request with problems is a 400 and is kept in
 * [refused]). A plain socket, because the JDK's HttpServer can neither reset a connection nor end a body early.
 * Anything but a POST (a model lookup) is a 404.
 */
internal class WireServer(private val format: WireFormat, private val clock: () -> Long) : Closeable {
    val answers = ConcurrentLinkedQueue<Answer>()
    val requests = CopyOnWriteArrayList<WireRequest>()
    val refused = CopyOnWriteArrayList<String>()

    private val listener = ServerSocket(0, BACKLOG, InetAddress.getLoopbackAddress())
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val gates = CopyOnWriteArrayList<CompletableDeferred<Unit>>()
    val port: Int get() = listener.localPort

    init {
        thread(isDaemon = true, name = "wire-server") {
            // accept() throws once close() has closed the listener.
            runCatching { while (true) serve(listener.accept()) }
        }
    }

    private fun serve(socket: Socket) {
        socket.tcpNoDelay = true
        sockets += socket
        val number = sockets.size
        thread(isDaemon = true, name = "wire-connection-$number") {
            socket.use {
                val input = BufferedInputStream(socket.getInputStream())
                try {
                    while (true) {
                        val request = read(input, number) ?: break
                        if (!answer(socket, input, answerTo(request))) break
                    }
                } catch (@Suppress("SwallowedException") e: IOException) {
                    // The app hung up; what it did about it is the test's to check.
                }
            }
        }
    }

    private fun answerTo(request: WireRequest): Answer {
        if (request.method != "POST") return Answer(listOf(Step.End), status = 404)
        requests += request
        val problems = format.problems(request)
        val next = if (problems.isEmpty()) answers.poll() else null
        if (next == null) refused += problems.ifEmpty { listOf("a request the test didn't expect") }
        return next ?: format.error(400, problems.joinToString("; "), waitSeconds = null)
    }

    /** Whether the connection is still good for another request. */
    private fun answer(socket: Socket, input: InputStream, answer: Answer): Boolean {
        val out = socket.getOutputStream()
        val head = "HTTP/1.1 ${answer.status} Status\r\n" + (answer.headers + ("Transfer-Encoding" to "chunked")).entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "\r\n"
        return answer.before.all { step(it, socket, input) } &&
            run { out.write(head.toByteArray()); out.flush(); true } &&
            answer.steps.all { step(it, socket, input) }
    }

    /** Does [step]; false when it was the connection's last. */
    private fun step(step: Step, socket: Socket, input: InputStream): Boolean {
        val out = socket.getOutputStream()
        when (step) {
            is Step.Send -> step.bytes.toList().chunked(step.size.coerceAtLeast(1)).forEach { chunk ->
                out.write("${chunk.size.toString(HEX)}\r\n".toByteArray() + chunk.toByteArray() + CRLF)
                out.flush()
            }
            is Step.Wait -> runBlocking { gates += step.gate; step.gate.await() }
            is Step.Silence -> {
                runCatching { input.read() }
                step.hungUp.complete(Unit)
            }
            Step.End -> out.write(LAST_CHUNK)
            is Step.EndAndHangUp -> {
                out.write(LAST_CHUNK)
                socket.close()
                step.closed.complete(Unit)
            }
            // Lingering for 0 seconds makes close() send a reset instead of an orderly end.
            Step.Reset -> socket.setSoLinger(true, 0)
            Step.Close -> Unit
        }
        return step is Step.Send || step is Step.Wait || step is Step.End
    }

    private fun read(input: InputStream, connection: Int): WireRequest? {
        val (method, path) = line(input)?.split(' ') ?: return null
        val headers = generateSequence { line(input)?.takeIf { it.isNotEmpty() } }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = input.readNBytes(headers["content-length"]?.toInt() ?: 0)
        return WireRequest(method, path, headers, body.decodeToString(), connection, clock())
    }

    /** A line up to its CRLF, or null at the end of the connection. */
    private fun line(input: InputStream): String? {
        val bytes = ByteArrayOutputStream()
        var b = input.read()
        while (b >= 0 && b != '\n'.code) {
            bytes.write(b)
            b = input.read()
        }
        return if (b < 0) null else bytes.toByteArray().decodeToString().trimEnd('\r')
    }

    override fun close() {
        listener.close()
        gates.forEach { it.complete(Unit) }
        sockets.forEach { runCatching { it.close() } }
    }

    private companion object {
        const val BACKLOG = 50
        const val HEX = 16
        val CRLF = "\r\n".toByteArray()
        val LAST_CHUNK = "0\r\n\r\n".toByteArray()
    }
}
