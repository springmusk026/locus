package dev.locus.core.agent.tools

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * What a tool left at a path when it changed it ([FileChange.left]), worked out from what it wrote rather than
 * read back afterwards: another app doesn't take [FileReads.locked], so a file read when the change is recorded
 * may already be that app's version, and undo or a rewind would then take it for the agent's
 * (docs/design/change-tracking.md, "What the agent left").
 */
sealed interface LeftState {
    /** Nothing is there: the tool deleted or moved it away. */
    data object Absent : LeftState

    /**
     * A file with this content's SHA-256 ([sha256], lowercase hex, as change records keep it). [text] is the
     * content, when the tool had it, so the diff can show the agent's version even if the file changed since.
     */
    class Present(val sha256: String, val text: String? = null) : LeftState {
        override fun equals(other: Any?) = other is Present && other.sha256 == sha256 && other.text == text

        override fun hashCode() = sha256.hashCode()

        // Never the text: it can be a whole file.
        override fun toString() = "Present($sha256)"
    }

    companion object {
        /** A file holding [text], written as its UTF-8 bytes (as [Workspace.writeText] and [ConnectedFiles.writeFile] write it). */
        fun of(text: String): Present = of(text.toByteArray(), text)

        /** A file holding exactly [bytes] ([text] being them as text, when the tool wrote text). */
        fun of(bytes: ByteArray, text: String? = null): Present = Present(hex(MessageDigest.getInstance("SHA-256").digest(bytes)), text)

        /**
         * A file with [file]'s content: what a tool copied it from (a source, a trash copy, a download), never the
         * path it wrote. Null when [file] isn't a regular file, or can't be read.
         */
        fun of(file: File?): Present? = if (file == null || !file.isFile) null else read { file.inputStream() }

        /**
         * A file with the content [open] streams. Null when it can't be read: the change is then read when it's
         * recorded, as before, and the tool never fails for it.
         */
        fun read(open: () -> InputStream): Present? = runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            open().use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            Present(hex(digest.digest()))
        }.getOrNull()

        private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

        private const val BUFFER = 64 * 1024
    }
}
