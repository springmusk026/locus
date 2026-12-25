package dev.locus.core.data.acp

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.di.IoDispatcher
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The full text of agent-chat items shortened for storage ([ExternalTranscriptCap]): one file per item in a folder per
 * chat, in no-backup storage like [ExternalQueueStore]. Deleting the chat deletes its folder; folders of chats that are
 * gone some other way (a restored backup, a delete cut short) go at the next [sweep]. A restored backup doesn't bring
 * them back: its chats show their items as shortened, with nothing to share. [dir] null keeps nothing (tests).
 */
@Singleton
class ExternalFullTexts(private val dir: File?, private val io: CoroutineDispatcher = Dispatchers.IO) {
    @Inject constructor(@ApplicationContext context: Context, @IoDispatcher io: CoroutineDispatcher) : this(File(context.noBackupFilesDir, DIR), io)

    /**
     * What each file last got (its text's length and hash), by path: an open chat keeps its items whole and is saved
     * every few seconds, so the same long text would otherwise be written again at each save.
     */
    private val written = ConcurrentHashMap<String, Long>()

    /** When this run of the app started keeping full texts: a temp file from before it is a leftover ([clearLeftovers]). */
    private val started = System.currentTimeMillis()

    /** The folders [clearLeftovers] has cleared this run. */
    private val cleared = ConcurrentHashMap.newKeySet<String>()

    /** A [ExternalTranscriptCap.Keeper] for one save of chat [chatId]: names the files at once, writes them in [Batch.write]. */
    internal fun batch(chatId: String): Batch = Batch(folderOf(chatId))

    /**
     * The full texts one save keeps. Named while the transcript is capped (any thread), written after (on [io]) and
     * before the row that names them is stored: a file that couldn't be written shows as not kept.
     */
    internal inner class Batch(private val folder: File?) : ExternalTranscriptCap.Keeper {
        private val pending = ArrayList<Triple<File, String, Long>>()

        /** Whether [write] has files to write. */
        val writes: Boolean get() = pending.isNotEmpty()

        override fun keep(key: String, text: String): String? {
            val folder = folder?.takeIf { SAFE.matches(key) } ?: return null
            val file = File(folder, key + SUFFIX)
            val stamp = (text.length.toLong() shl Int.SIZE_BITS) or (text.hashCode().toLong() and LOW_BITS)
            // The cache only saves a write while the file is still there (a sweep or a cleared app may have removed it).
            if (written[file.path] != stamp || !file.isFile) pending += Triple(file, text, stamp)
            return file.name
        }

        /** Writes the named files; false when one couldn't be written (a full disk), so the row naming it isn't stored. */
        suspend fun write(): Boolean {
            if (pending.isEmpty()) return true
            var all = true
            withContext(io) {
                folder?.let { clearLeftovers(it) }
                for ((file, text, stamp) in pending) {
                    // A save cancelled (the chat deleted) stops here rather than writing into a folder the delete removed.
                    coroutineContext.ensureActive()
                    runCatching { write(file, text) }.onSuccess { written[file.path] = stamp }.onFailure { all = false }
                }
            }
            pending.clear()
            return all
        }
    }

    /**
     * Deletes the temp files a run that ended mid-write (the app killed) left in [folder], once a run, before the first
     * write into it. Only `.tmp` files from before this run: one a save of this run is writing is never touched.
     */
    private fun clearLeftovers(folder: File) {
        if (!cleared.add(folder.path)) return
        folder.listFiles { f -> f.isFile && f.name.endsWith(TMP) && f.lastModified() < started }?.forEach { it.delete() }
    }

    private fun write(file: File, text: String) {
        val folder = checkNotNull(file.parentFile).apply { mkdirs() }
        // A temp file of its own: two saves of the chat (a title from the agent's list, an open) may write the same item at once.
        val tmp = File.createTempFile(file.name, TMP, folder)
        try {
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.delete()
                check(tmp.renameTo(file))
            }
        } finally {
            tmp.delete()
        }
    }

    /** The full text [name] of chat [chatId] ([ExternalShortened.file]), when it's still on the phone. */
    suspend fun file(chatId: String, name: String): File? = withContext(io) {
        folderOf(chatId)?.takeIf { SAFE_FILE.matches(name) }?.let { File(it, name) }?.takeIf { it.isFile }
    }

    /** Deletes chat [chatId]'s full texts; false when some are still there. */
    suspend fun delete(chatId: String): Boolean {
        val folder = folderOf(chatId) ?: return true
        val gone = withContext(io) { folder.deleteRecursively() }
        written.keys.removeIf { it.startsWith(folder.path + File.separator) }
        return gone
    }

    /** Deletes the folders of chats [exists] says are gone. */
    suspend fun sweep(exists: suspend (String) -> Boolean) {
        val folders = withContext(io) { dir?.listFiles()?.filter { it.isDirectory }.orEmpty() }
        for (folder in folders) if (!exists(folder.name)) delete(folder.name)
    }

    private fun folderOf(chatId: String): File? = dir?.takeIf { SAFE.matches(chatId) }?.let { File(it, chatId) }

    private companion object {
        const val DIR = "agent-full-texts"
        const val SUFFIX = ".txt"
        const val TMP = ".tmp"
        const val LOW_BITS = 0xffffffffL

        /** Chat ids are UUIDs and item keys Locus's own ("a12"); anything else never becomes a path. */
        val SAFE = Regex("[A-Za-z0-9_-]{1,80}")
        val SAFE_FILE = Regex("[A-Za-z0-9_-]{1,80}\\.txt")
    }
}
