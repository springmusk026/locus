package dev.locus

import android.content.Context
import android.net.Uri
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.di.ApplicationScope
import dev.locus.core.data.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
 * Each record is appended, so a write cut short by the process dying loses at most that one record. The files are
 * read and written on [io], one call at a time and in the order the calls were made, so a read sees every write and
 * delete asked for before it.
 */
@Singleton
class IntentResults internal constructor(
    private val dir: File,
    private val io: CoroutineDispatcher,
    /** Where [keepOnly]'s deletes run: it's called while the saved state is built, which can't wait for them. */
    private val scope: CoroutineScope,
) {
    @Inject constructor(@ApplicationContext context: Context, @IoDispatcher io: CoroutineDispatcher, @ApplicationScope scope: CoroutineScope) :
        this(File(context.noBackupFilesDir, "intent-results"), io, scope)

    /** Taken by each read, write and delete in turn: a fair lock, so they run in the order they were asked for. */
    private val lock = Mutex()

    /** The keys whose chat this process opened or reopened ([firstHere]): their mark, if any, is in SharedDrafts. */
    private val here: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /**
     * The chat an intent opens, and the draft it opens with (none for New chat and Voice, nor for a share into a chat
     * that was there before: its box has the text already). [replayed] when it's read
     * from a record: it opened before, so it isn't opened again when it's on top. [shared] when the draft is another
     * app's words (a share's or a selection's, #709): a record written before the mark was kept says so by its draft,
     * since only those intents open a chat with one.
     */
    data class Opened(val chatId: String, val draft: String?, val replayed: Boolean = false, val shared: Boolean = draft != null)

    /** What [key]'s intent did before: each shared file's place in the workspace by its URI, and the chat it opened. */
    data class Record(val imported: Map<String, String> = emptyMap(), val opened: Opened? = null)

    suspend fun read(key: String): Record = lock.withLock { withContext(io) { readNow(key) } }

    private fun readNow(key: String): Record {
        val f = file(key)?.takeIf { it.isFile } ?: return Record()
        val imported = mutableMapOf<String, String>()
        var opened: Opened? = null
        try {
            DataInputStream(f.inputStream().buffered()).use { input ->
                while (true) {
                    when (input.read()) {
                        IMPORTED -> imported[input.text()] = input.text()
                        OPENED -> opened = Opened(input.text(), input.text().takeIf { input.readBoolean() }, replayed = true)
                        SHARED -> opened = opened?.copy(shared = input.readBoolean())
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
    suspend fun imported(key: String, uri: Uri, path: String) = append(key) { writeByte(IMPORTED); text(uri.toString()); text(path) }

    /**
     * [key]'s intent's chat exists: [chatId], with [draft], [shared] when that draft is another app's words. Returns
     * once the record is written.
     */
    suspend fun opened(key: String, chatId: String, draft: String?, shared: Boolean = draft != null) {
        here += key
        // The mark after the chat, in the same write: a reader before this version stops at it and keeps the chat.
        append(key) {
            writeByte(OPENED)
            text(chatId)
            text(draft.orEmpty())
            writeBoolean(draft != null)
            writeByte(SHARED)
            writeBoolean(shared)
        }
    }

    /**
     * True the first time it's asked for [key] in this process, unless this process wrote [key]'s chat ([opened]):
     * a replayed chat whose mark this process doesn't hold yet (#745).
     */
    fun firstHere(key: String): Boolean = here.add(key)

    /**
     * Deletes every record but [keys]': those of intents no saved state can replay any more. Returns at once; the
     * deletes run before any read or write asked for after this call.
     */
    fun keepOnly(keys: Set<String>) {
        val keep = keys.toSet()
        // Undispatched, so the lock is queued for now, ahead of whatever is asked next.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            lock.withLock { withContext(io) { dir.listFiles()?.filter { it.name !in keep }?.forEach { it.delete() } } }
        }
    }

    private suspend fun append(key: String, write: DataOutputStream.() -> Unit) {
        val f = file(key) ?: return
        lock.withLock {
            withContext(io) {
                // Best effort: without the record a replay still opens its chat, only maybe a second one.
                runCatching {
                    dir.mkdirs()
                    DataOutputStream(java.io.FileOutputStream(f, true).buffered()).use { it.write() }
                }
            }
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

        /** Whether the chat just before it opened with another app's words ([Opened.shared]). */
        const val SHARED = 3

        /** Far more than a draft (20,000 characters and a file list) or a path takes; a damaged length can't be. */
        const val MAX_TEXT_BYTES = 4_000_000
    }
}
