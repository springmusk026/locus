package dev.locus.core.data.mcp

import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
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
class McpReplyTooLarge(mb: Int = McpReplyCaps.MAX_MB) : IOException("The MCP server replied with more than $mb MB, so Locus stopped reading the reply.")

/** The cap on what an MCP server may send at once, and what the model reads when it's hit. */
object McpReplyCaps {
    const val MAX_MB = 24

    /** One reply body, one event of an event stream (its total is never capped), or one line from a local server. */
    const val MAX_BYTES = MAX_MB * 1024L * 1024

    /**
     * One line (one message) from a local server. The MCP SDK's stdio transport already refuses a longer one
     * (`ReadBuffer`'s 16 MiB frame limit, kotlin-sdk 0.16) and closes the connection; [LineCap] counts the same, so
     * Locus can say what happened and start the server afresh.
     */
    const val LOCAL_MAX_MB = 16
    const val LOCAL_MAX_BYTES = LOCAL_MAX_MB * 1024L * 1024

    /** Whether [e] (or what caused it) is a reply over the cap. */
    fun hit(e: Throwable): Boolean = generateSequence(e) { it.cause }.any { it is McpReplyTooLarge }

    /** Locus's own words for the model; the connection was closed, and the next call opens a new one. */
    fun message(server: String, mb: Int = MAX_MB): String =
        "“$server” replied with more than $mb MB, so Locus stopped reading the reply and will reconnect for the next call. " +
            "The call may have run on the server: check before calling it again. Ask for less at once (fewer or smaller results, or a page at a time)."
}

/**
 * Caps every reply body of a remote MCP connection ([mcpHttpClient]) at [max] bytes. An event stream
 * (`text/event-stream`) is capped per event instead, counted from the blank line that ends the one before, so a
 * stream that stays open for hours is never cut for its total. A body that says it's over the cap is refused before
 * it's read.
 */
internal class ReplyCap(private val max: Long = McpReplyCaps.MAX_BYTES) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val response = chain.proceed(chain.request())
        val body = response.body
        val type = body.contentType()
        val events = type?.type == "text" && type.subtype == "event-stream"
        if (!events && body.contentLength() > max) {
            response.close()
            throw McpReplyTooLarge()
        }
        val capped = CappedSource(body.source(), max, events).buffer()
        return response.newBuilder().body(capped.asResponseBody(type, body.contentLength())).build()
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
 * the stdio transport frames them) passes [max] bytes, the SDK's own limit ([McpReplyCaps.LOCAL_MAX_MB]). [tripped]
 * stays set, so the server can be stopped and the next call start a fresh one.
 */
internal class LineCap(input: InputStream, private val max: Long = McpReplyCaps.LOCAL_MAX_BYTES) : FilterInputStream(input) {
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
                throw McpReplyTooLarge(McpReplyCaps.LOCAL_MAX_MB)
            }
        }
    }

    private companion object {
        const val NEWLINE = '\n'.code.toByte()
    }
}
