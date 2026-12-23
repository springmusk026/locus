package dev.locus.core.data.backup

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * What a backup without keys and passwords cleans in the files it copies (#847): agent-home's text files, the settings
 * file and the long tool outputs Locus saved in the workspace. Each file it reads is checked and written to [scratch], and
 * the archive is given that copy, so what is checked is what goes into the backup; the phone's own files are never
 * written. One file is read into memory at a time. Null in [BackupSources] for a backup with the keys, which copies every file as it was.
 */
class BackupCleaning internal constructor(
    internal val text: BackupText,
    internal val scratch: File,
    /** Called before each file: throws to stop (a cancelled backup). */
    private val check: () -> Unit = {},
) {
    companion object {
        private val SAVED_OUTPUT = Regex("""(?:^|/)\.locus/out/[^/]+\.log$""")

        /** Cleaning with the vault's [values] and the credential patterns, its copies under [scratch]. */
        fun create(values: Collection<String>, scratch: File, check: () -> Unit = {}): BackupCleaning = BackupCleaning(BackupText(values), scratch, check)
    }

    /**
     * [item]'s file read (as the archive would read it: a file gone or cut short since the plan fails the backup),
     * [clean]ed when it is UTF-8 text, and written to the scratch copy with the file's time. A binary file is left alone
     * (null from [clean] keeps the bytes too). Returns the item for the copy; [changed] is called when its text changed.
     */
    internal fun copy(item: BackupArchive.Item, changed: () -> Unit = {}, clean: (String) -> String?): BackupArchive.Item {
        check()
        val file = item.file
        val bytes = file?.let { read(item) }
        if (bytes != null && bytes.size < item.bytes) throw BackupFiles.changed(item.entry)
        val text = bytes?.let(::utf8)
        if (file == null || bytes == null || text == null) return item
        val out = clean(text)?.takeIf { it != text }?.encodeToByteArray()?.also { changed() } ?: bytes
        val target = File(scratch, item.entry)
        target.parentFile?.mkdirs()
        target.writeBytes(out)
        target.setLastModified(file.lastModified())
        return BackupArchive.Item(item.entry, target, out.size.toLong())
    }

    /** [item]'s bytes; a file that can't be read fails the backup with its name (#855), one that is gone or changed as such. */
    private fun read(item: BackupArchive.Item): ByteArray = try {
        BackupFiles.open(item).use { it.readBytes() }
    } catch (e: BackupFilesChangedException) {
        throw e
    } catch (e: java.io.IOException) {
        throw java.io.IOException("Locus can't read ${item.entry}, so it can't be backed up", e)
    }

    /**
     * Locus's own copy of a long tool result in the workspace (`.locus/out/…`, core/agent `SavedOutput`), cleaned: it was
     * scrubbed when saved, but with the vault as it was then. Any other workspace file is the user's and goes as it is.
     */
    internal fun savedOutput(item: BackupArchive.Item): BackupArchive.Item =
        if (SAVED_OUTPUT.containsMatchIn(item.entry)) copy(item) { text.text(it) } else item

    /** [bytes] as text, or null when they aren't UTF-8 or hold a NUL: a binary file. */
    private fun utf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString().takeIf { '\u0000' !in it }
    } catch (_: CharacterCodingException) {
        null
    }
}
