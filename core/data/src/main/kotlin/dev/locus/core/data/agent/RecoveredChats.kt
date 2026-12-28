package dev.locus.core.data.agent

import java.io.File
import java.io.IOException

/**
 * What startup recovery found in the chats that don't end on a finished reply, so the next start doesn't read them in
 * full again (#557): a chat left on a question or a stopped tool stays that way for as long as nobody writes in it.
 *
 * Each is kept with the message the chat ended on. History is only ever added to, so while that is still the chat's
 * end, everything before it is what was read then. Only chats with nothing left to answer are kept. Losing [file]
 * costs one more read, so it isn't flushed to the disk; one that can't be read counts as empty.
 */
internal class RecoveredChats(private val file: File) {
    /** The chat ends on message [leaf]; [unfinished]: its last turn never finished, so it offers Continue. */
    private data class Found(val leaf: String, val unfinished: Boolean)

    private val lock = Any()
    private var saved: Map<String, Found> = emptyMap()
    private val found = HashMap<String, Found>()

    /** Chats deleted in this process: a recovery still under way keeps nothing of them. */
    private val gone = HashSet<String>()

    /** Before a start's recovery. */
    fun load() = synchronized(lock) {
        saved = read()
        found.clear()
    }

    /**
     * Recovers [chatId], which ends on message [leaf] (null: it has none). [known] gets whether it's unfinished when an
     * earlier start found that already; else [read] reads the chat in full and says so (null: the chat has a new end now).
     */
    suspend fun recover(chatId: String, leaf: String?, known: (Boolean) -> Unit, read: suspend () -> Boolean?) {
        if (leaf == null) return
        val before = synchronized(lock) { saved[chatId] }?.takeIf { it.leaf == leaf }
        if (before != null) known(before.unfinished)
        val now = before ?: read()?.let { Found(leaf, it) }
        if (now != null) synchronized(lock) { found[chatId] = now }
    }

    /** After it. Replaces what was kept: chats finished since go with that. */
    fun save() = synchronized(lock) {
        found -= gone
        if (found != saved) write(found)
        saved = found.toMap()
    }

    /** Chats [chatIds] are deleted: nothing of them stays here. False when it couldn't be cleared. */
    fun forget(chatIds: Collection<String>): Boolean = synchronized(lock) {
        gone += chatIds
        saved = saved - chatIds.toSet()
        // From the file: this process may not have read it yet.
        val kept = read()
        if (chatIds.none(kept::containsKey)) true else write(kept - chatIds.toSet())
    }

    private fun read(): Map<String, Found> = runCatching { file.readLines() }.getOrDefault(emptyList()).mapNotNull(::parse).toMap()

    /** False when the file still says what it did: one that can't be written is deleted instead. */
    private fun write(chats: Map<String, Found>): Boolean {
        val part = File(file.path + ".part")
        val written = try {
            part.writeText(chats.entries.joinToString("") { (chat, f) -> listOf(RULES, chat, f.leaf, f.unfinished).joinToString("\t", postfix = "\n") })
            part.renameTo(file)
        } catch (_: IOException) {
            false
        }
        if (written) return true
        part.delete()
        return file.delete() || !file.exists()
    }

    private fun parse(line: String): Pair<String, Found>? {
        val parts = line.split('\t')
        if (parts.size != FIELDS || parts.first() != RULES) return null
        val (_, chat, leaf) = parts
        return parts.last().toBooleanStrictOrNull()?.let { chat to Found(leaf, it) }
    }

    companion object {
        /** Under `noBackupFilesDir`. */
        const val FILE = "recovered-chats"

        /** Raise it when [dev.locus.core.agent.recoverTranscript] decides differently: chats are then read once more. */
        private const val RULES = "1"
        private const val FIELDS = 4
    }
}
