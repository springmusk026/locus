package dev.locus.core.data.mcp

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

/**
 * A reply from an MCP server over [McpReplyCaps.MAX_BYTES] (docs/design/mcp-connectors.md, "Pictures in replies"):
 * Locus stopped reading it. The SDK reads a reply whole into memory before Locus sees it, so this is what bounds that.
 */
class McpReplyTooLarge : IOException("The MCP server replied with more than ${McpReplyCaps.MAX_MB} MB, so Locus stopped reading the reply.")

/** The cap on what an MCP server may send at once, and what the model reads when it's hit. */
object McpReplyCaps {
    /**
     * One number for every reply: the MCP SDK's own frame limit (`ReadBuffer`, 16 MiB, kotlin-sdk 0.17), so Locus's
     * cap is always met first and the model reads Locus's words, not the SDK's.
     */
    const val MAX_MB = 16

    /** One reply body, one event of the standalone GET event stream (its total is never capped), or one stdio line. */
    const val MAX_BYTES = MAX_MB * 1024L * 1024

    /** An error reply's body (non-2xx) is cut quietly here, so its HTTP status (a 401 for sign-in) still reaches the SDK. */
    const val ERROR_BODY_BYTES = 64 * 1024L

    /**
     * Whether [e] (or what caused it) is a reply over the cap: Locus's own, or the SDK's frame limit, or memory running
     * out while a reply was read.
     */
    fun hit(e: Throwable): Boolean = generateSequence(e) { it.cause }.any {
        it is McpReplyTooLarge || it is io.modelcontextprotocol.kotlin.sdk.shared.TooLongFrameException || it is OutOfMemoryError
    }

    /** Locus's own words for the model; the connection was closed, and the next call opens a new one. */
    fun message(server: String): String =
        "“$server” replied with more than $MAX_MB MB, so Locus stopped reading the reply and will reconnect for the next call. " +
            "The call may have run on the server: check before calling it again. Ask for less at once (fewer or smaller results, or a page at a time)."
}

/**
 * Caps every reply body of a remote MCP connection ([mcpHttpClient]) at [max] bytes in all. Only the standalone event
 * stream a client opens with GET (`text/event-stream`, which may stay open for hours) is capped per event instead,
 * counted from the blank line that ends the one before: a POST's reply, even as an event stream, is read whole into
 * memory before the SDK sees it, so its total is what counts. A body that says it's over the cap is refused before
 * it's read. An error reply (not 2xx) is cut quietly at [errorMax], never failed, so the status shows through. A 401's
 * gets [UNAUTHORIZED] in front: the SDK reports a refusal written as a JSON-RPC error without its status, and only the
 * status says that the sign-in has to be renewed. The SDK reads leniently, so a bare word there would pass as a JSON
 * value and lose the status too: the brace makes it broken JSON.
 */
internal class ReplyCap(private val max: Long = McpReplyCaps.MAX_BYTES, private val errorMax: Long = McpReplyCaps.ERROR_BODY_BYTES) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        val body = response.body
        val type = body.contentType()
        if (!response.isSuccessful) return refusal(response)
        val events = request.method == "GET" && type?.type == "text" && type.subtype == "event-stream"
        if (!events && body.contentLength() > max) {
            response.close()
            throw McpReplyTooLarge()
        }
        val capped = CappedSource(body.source(), max, events).buffer()
        return response.newBuilder().body(capped.asResponseBody(type, body.contentLength())).build()
    }

    private fun refusal(response: Response): Response {
        val type = response.body.contentType()
        val cut = CutSource(response.body.source(), errorMax).buffer()
        if (response.code != HTTP_UNAUTHORIZED) return response.newBuilder().body(cut.asResponseBody(type, -1)).build()
        val marked = (UNAUTHORIZED + cut.use { it.readUtf8() }).take(errorMax.toInt()).toResponseBody(type)
        return response.newBuilder().removeHeader("Content-Length").body(marked).build()
    }

    private companion object {
        const val HTTP_UNAUTHORIZED = 401

        /** Starts with what no JSON can: the SDK takes a bare word for a JSON string, and fails on it without the status. */
        const val UNAUTHORIZED = ": HTTP 401: "
    }
}

/** [delegate]'s first [max] bytes, then its end: the rest is never read. */
private class CutSource(delegate: Source, private val max: Long) : ForwardingSource(delegate) {
    private var read = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
        if (read >= max) return -1
        val n = super.read(sink, minOf(byteCount, max - read))
        if (n > 0) read += n
        return n
    }
}

/** [delegate], failing with [McpReplyTooLarge] past [max] bytes in all, or with [events], in one event. */
private class CappedSource(delegate: Source, private val max: Long, private val events: Boolean) : ForwardingSource(delegate) {
    private val chunk = Buffer()
    private val counter = EventCounter(max)
    private var total = 0L

    override fun read(sink: Buffer, byteCount: Long): Long {
        val n = super.read(chunk, byteCount)
        if (n > 0) {
            val bytes = chunk.readByteArray()
            if (events) counter.add(bytes, bytes.size) else total += n
            if (total > max) throw McpReplyTooLarge()
            sink.write(bytes)
        }
        return n
    }
}

/**
 * Counts the bytes of the event being read in a `text/event-stream`, starting again at each blank line (a line
 * ends with LF, CR or CRLF, as the HTML standard's event stream format says); throws past [max].
 */
private class EventCounter(private val max: Long) {
    private var event = 0L
    private var line = 0L
    private var afterCr = false

    fun add(bytes: ByteArray, length: Int) {
        for (i in 0 until length) {
            when (bytes[i]) {
                LF -> if (afterCr) afterCr = false else endLine()
                CR -> {
                    afterCr = true
                    endLine()
                }
                else -> {
                    afterCr = false
                    line++
                    if (++event > max) throw McpReplyTooLarge()
                }
            }
        }
    }

    private fun endLine() {
        if (line == 0L) event = 0L
        line = 0L
    }

    private companion object {
        const val LF = '\n'.code.toByte()
        const val CR = '\r'.code.toByte()
    }
}

/**
 * A local (stdio) server's standard output, failing with [McpReplyTooLarge] once one line (one JSON-RPC message, as
 * the stdio transport frames them) passes [max] bytes, the SDK's own limit ([McpReplyCaps.MAX_BYTES]), counted so Locus's error comes first. [tripped]
 * stays set, so the server can be stopped and the next call start a fresh one.
 */
internal class LineCap(input: InputStream, private val max: Long = McpReplyCaps.MAX_BYTES) : FilterInputStream(input) {
    @Volatile var tripped = false
        private set
    private var line = 0L

    override fun read(): Int {
        val b = super.read()
        if (b >= 0) count(byteArrayOf(b.toByte()), 0, 1)
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, len)
        if (n > 0) count(b, off, n)
        return n
    }

    private fun count(b: ByteArray, off: Int, n: Int) {
        for (i in off until off + n) {
            if (b[i] == NEWLINE) line = 0L else line++
            if (line > max) {
                tripped = true
                throw McpReplyTooLarge()
            }
        }
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}
