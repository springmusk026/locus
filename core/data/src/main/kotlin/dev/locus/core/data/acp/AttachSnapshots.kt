package dev.locus.core.data.acp

import dev.locus.core.remote.SyncRules
import dev.locus.core.data.repository.AttachmentFiles
import dev.locus.core.data.repository.CopyRoom
import dev.locus.core.data.repository.copyCapped
import dev.locus.core.model.FileTrees
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import kotlin.coroutines.CoroutineContext

/**
 * Copies of the files being sent to a coding agent, one per file while it's checked and sent ([take]). The attached file
 * is Locus's copy in the workspace's inbox, where Linux can write; its snapshot is in [dir], in Locus's cache, which Linux
 * can't name. So the bytes that are checked are the bytes that go, without holding them in memory.
 */
internal class AttachSnapshots(private val dir: File, private val files: AttachmentFiles, private val freeBytes: (File) -> Long) {
    /** [dir], without what a process that ended while sending left there. */
    private val clean: File by lazy { dir.also { FileTrees.delete(it) } }

    /**
     * Copies [source], read without following a link, and runs [block] with the copy. The copy is gone when this returns,
     * throws or is cancelled. Throws [NoSpaceException] when the phone hasn't room for [copies] of it ([CopyRoom]), also when
     * it grew since it was measured.
     */
    suspend fun <T> take(source: File, copies: Int, block: suspend (AttachSnapshot) -> T): T {
        // The cache can be cleared at any time, so the folder is made for each one.
        clean.mkdirs()
        val room = CopyRoom.of(freeBytes(clean)) / copies
        if (source.length() > room) throw NoSpaceException()
        val copy = File.createTempFile("file", ".tmp", clean)
        try {
            val context = currentCoroutineContext()
            val size = files.read(source) { input -> copy.outputStream().use { copyCapped(StoppableInput(input, context), it) { size -> size <= room } } }
            return block(AttachSnapshot(copy, size ?: throw NoSpaceException(), context))
        } finally {
            copy.delete()
        }
    }
}

/** The phone hasn't room for the copies a file needs on its way. */
internal class NoSpaceException : IOException("No space left for a copy of the file.")

/** What was read of an attached file, [size] bytes at [file]. */
internal class AttachSnapshot(private val file: File, val size: Long, private val context: CoroutineContext) {
    /** The bytes from the start; reading stops with the send. */
    fun open(): InputStream = StoppableInput(file.inputStream(), context)

    /** All of it in memory: only for what goes inside the message, at most [AgentAttachments.MAX_INLINE]. */
    fun bytes(): ByteArray {
        check(size <= AgentAttachments.MAX_INLINE) { "$size bytes are too many to hold in memory" }
        return open().use { it.readBytes() }
    }

    fun holds(values: Collection<String>): Boolean = open().use { SyncRules.containsSecret(it, values) }

    /** No NUL byte in its first 8 KB and valid UTF-8 there: text, whatever its type says. */
    fun looksLikeText(): Boolean {
        val head = open().use { it.head(TEXT_PROBE) }
        val chars = CharBuffer.allocate(TEXT_PROBE)
        // A character the probe cuts in two isn't an error: more follows.
        return head.none { it == 0.toByte() } && !Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(head), chars, size <= TEXT_PROBE).isError
    }

    private fun InputStream.head(max: Int): ByteArray {
        val buffer = ByteArray(max)
        var total = 0
        while (total < max) {
            val n = read(buffer, total, max - total)
            if (n < 0) break
            total += n
        }
        return buffer.copyOf(total)
    }

    private companion object {
        const val TEXT_PROBE = 8 * 1024
    }
}

/** [input] that throws the cancellation of [context] instead of reading on. */
internal class StoppableInput(input: InputStream, private val context: CoroutineContext) : FilterInputStream(input) {
    override fun read(): Int {
        context.ensureActive()
        return super.read()
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        context.ensureActive()
        return super.read(b, off, len)
    }
}
