package dev.locus

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What each waiting intent ([PendingIntents]) has done so far towards the chat it opens, one small file per intent in
 * [dir] (app storage that isn't backed up), named by the intent's key: the shared files already copied into `inbox/`
 * and, once it exists, the chat and its draft. An intent stays in the saved state until its chat is on screen, so
 * Android can stop Locus halfway and replay it; with this record the replay opens the same chat with the same draft
 * and copies no file twice, instead of making a second chat (#715). The saved state written after the chat opened may
 * never reach Android (it's written at onStop), so a record outlives its intent until a saved state without the intent
 * is written ([PendingIntents]) or a fresh start finds it left over.
 *
 * Each record is appended, so a write cut short by the process dying loses at most that one record.
 */
@Singleton
class IntentResults internal constructor(private val dir: File) {
    @Inject constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, "intent-results"))

    /**
     * The chat an intent opens, and the draft it opens with (none for New chat and Voice). [replayed] when it's read
     * from a record: it opened before, so it isn't opened again when it's on top.
     */
    data class Opened(val chatId: String, val draft: String?, val replayed: Boolean = false)

    /** What [key]'s intent did before: each shared file's place in the workspace by its URI, and the chat it opened. */
    data class Record(val imported: Map<String, String> = emptyMap(), val opened: Opened? = null)

    fun read(key: String): Record {
        val f = file(key)?.takeIf { it.isFile } ?: return Record()
        val imported = mutableMapOf<String, String>()
        var opened: Opened? = null
        try {
            DataInputStream(f.inputStream().buffered()).use { input ->
                while (true) {
                    when (input.read()) {
                        IMPORTED -> imported[input.text()] = input.text()
                        OPENED -> opened = Opened(input.text(), input.text().takeIf { input.readBoolean() }, replayed = true)
                        else -> break
                    }
                }
            }
        } catch (_: IOException) {
            // A record cut short (EOFException) or damaged: what came before it still counts.
        }
        return Record(imported, opened)
    }

    /** [key]'s intent copied the shared file [uri] to [path]. */
    fun imported(key: String, uri: Uri, path: String) = append(key) { writeByte(IMPORTED); text(uri.toString()); text(path) }

    /** [key]'s intent's chat exists: [chatId], with [draft]. */
    fun opened(key: String, chatId: String, draft: String?) = append(key) {
        writeByte(OPENED)
        text(chatId)
        text(draft.orEmpty())
        writeBoolean(draft != null)
    }

    /** Deletes every record but [keys]': those of intents no saved state can replay any more. */
    fun keepOnly(keys: Set<String>) {
        dir.listFiles()?.filter { it.name !in keys }?.forEach { it.delete() }
    }

    private fun append(key: String, write: DataOutputStream.() -> Unit) {
        val f = file(key) ?: return
        // Best effort: without the record a replay still opens its chat, only maybe a second one.
        runCatching {
            dir.mkdirs()
            DataOutputStream(java.io.FileOutputStream(f, true).buffered()).use { it.write() }
        }
    }

    /** Only keys [PendingIntents] gives: nothing outside [dir]. */
    private fun file(key: String): File? = File(dir, key).takeIf { WaitingShareFiles.NAME.matches(key) }

    private fun DataOutputStream.text(s: String) {
        val bytes = s.toByteArray(Charsets.UTF_8)
        writeInt(bytes.size)
        write(bytes)
    }

    private fun DataInputStream.text(): String {
        val size = readInt()
        if (size !in 0..MAX_TEXT_BYTES) throw EOFException()
        return String(ByteArray(size).also(::readFully), Charsets.UTF_8)
    }

    private companion object {
        const val IMPORTED = 1
        const val OPENED = 2

        /** Far more than a draft (20,000 characters and a file list) or a path takes; a damaged length can't be. */
        const val MAX_TEXT_BYTES = 4_000_000
    }
}
