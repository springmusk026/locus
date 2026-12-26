package dev.locus.core.agent.tools

import dev.locus.core.agent.ToolException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** What a write that fails half-way (a full disk, a storage app that stops answering) leaves behind, and text that isn't UTF-8. */
internal object FailedWrites {
    /**
     * Runs [write], which replaces [target]'s contents after [before] was kept. When it throws, the earlier version is
     * put back and the error goes on. When that fails too, the change is recorded in [changes], so the chat shows it
     * and can undo it, and the error says where the earlier version is.
     */
    fun replacing(ws: Workspace, target: EditTarget, before: TrashEntry, changes: MutableList<Touched>, write: () -> Unit) {
        try {
            write()
        } catch (@Suppress("TooGenericExceptionCaught", "SwallowedException") e: Exception) {
            val kept = ws.trashPayload(before.id)
            if (kept != null && runCatching { target.putBack(kept) }.getOrDefault(false)) {
                ws.purgeTrash(before.id)
                throw e
            }
            changes += Touched(target.stored, existedBefore = true, beforeTrashId = before.id)
            throw ToolException(
                "Couldn't finish writing ${target.display} (${e.message ?: "the write failed"}), and it may be cut off now. " +
                    "Its earlier version is in the workspace trash, where the user can restore it.",
            )
        }
    }

    /** Runs [write], which makes the new file [stored]. When it throws and [left] says a file is there, the change is recorded. */
    fun creating(stored: String, changes: MutableList<Touched>, left: () -> Boolean, write: () -> Unit) {
        try {
            write()
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            if (runCatching(left).getOrDefault(false)) changes += Touched(stored, existedBefore = false, beforeTrashId = null)
            throw e
        }
    }

    /** Whether both streams hold the same bytes; closes both. */
    fun same(a: InputStream, b: InputStream): Boolean = a.buffered().use { x ->
        b.buffered().use { y ->
            var byte = x.read()
            var equal = byte == y.read()
            while (equal && byte >= 0) {
                byte = x.read()
                equal = byte == y.read()
            }
            equal
        }
    }
}

/** Text files as the edit tools need them: read exactly, or not at all. */
internal object Utf8Text {
    /** [bytes] as text, or null when they aren't UTF-8 (writing them back would change every character that isn't). */
    fun decode(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        null
    }

    /** Why the file shown as [display] isn't edited; [connected]: it's in a connected folder, which commands don't reach. */
    fun refusal(display: String, connected: Boolean): ToolException = ToolException(
        "'$display' isn't UTF-8 text (it may be Latin-1 or Windows-1252), so it wasn't changed: writing it back would damage its other characters. " +
            (if (connected) "Copy it into the workspace with copy_path, then convert" else "Convert") +
            " it with iconv in run_command (for example: iconv -f WINDOWS-1252 -t UTF-8 old.txt > new.txt) and work on the converted file.",
    )

    /**
     * Refuses to replace a file that isn't UTF-8 with [content] that has U+FFFD in it: that is what read_file showed in
     * place of the characters it couldn't read, and they would be lost.
     */
    fun requireNoLoss(target: EditTarget, content: String) {
        if (REPLACEMENT in content) target.readText()
    }

    private const val REPLACEMENT = '\uFFFD'
}
