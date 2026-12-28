package dev.locus.core.data.mcp

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.agent.ToolException
import dev.locus.core.agent.tools.PreparedImage
import dev.locus.core.agent.tools.ToolImageStore
import dev.locus.core.data.backup.PendingRestore
import dev.locus.core.database.ConversationDao
import dev.locus.core.database.MessageDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** The database reads [ConnectorImages.sweep] needs: which chats still exist, and which messages name a folder's files. */
interface KeptPictureRows {
    /** Those of [chatIds] that are still chats. */
    suspend fun existing(chatIds: List<String>): Set<String>

    /** The parts JSON of every message that holds [fragment]. */
    suspend fun mentioning(fragment: String): List<String>

    companion object {
        fun of(conversations: ConversationDao, messages: MessageDao) = object : KeptPictureRows {
            override suspend fun existing(chatIds: List<String>) = conversations.existingIds(chatIds).toSet()
            override suspend fun mentioning(fragment: String) = messages.partsMentioning(fragment)
        }
    }
}

/**
 * Private copies of the pictures MCP servers returned (docs/design/mcp-connectors.md, "Pictures in replies"):
 * `filesDir/connector-images/<chat id>/<sha256>.png|jpg`, each written once and made read-only
 * ([ToolImageStore]), at most [maxChatBytes] per chat. Names come only from the content's hash and the chat's
 * id, which must look like an id ([safe]); nothing a server sends becomes a name or a path. Not in backups.
 *
 * A forked chat's copied messages keep pointing at the source chat's folder, so a chat's folder isn't simply
 * deleted with it: [sweep] removes, from each folder whose chat is gone, the files no remaining message names.
 * Writes and sweeps take one lock, so a sweep never sees half a copy, and a sweep waits while a restore can
 * still roll back ([restoreSettled]): the database in place then may not be the one that stays.
 */
@Singleton
class ConnectorImages(
    private val root: File,
    private val rows: KeptPictureRows,
    private val restoreSettled: () -> Boolean = { true },
    private val maxChatBytes: Long = MAX_CHAT_BYTES,
) {
    @Inject constructor(@ApplicationContext context: Context, conversations: ConversationDao, messages: MessageDao) : this(
        File(context.filesDir, DIR),
        KeptPictureRows.of(conversations, messages),
        { !PendingRestore.forApp(context).swapInProgress() },
    )

    private val lock = Mutex()
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Keeps [image] for chat [chatId] and returns its file, the same one for the same bytes. Null when the chat's
     * pictures would go over [maxChatBytes], the id isn't one, or the copy couldn't be written.
     */
    suspend fun save(chatId: String, image: PreparedImage): File? = lock.withLock {
        withContext(Dispatchers.IO) {
            val folder = safe(chatId)?.let { File(root, it) } ?: return@withContext null
            val store = ToolImageStore { folder }
            val target = store.fileFor(image)
            when {
                target.isFile && target.length() == image.bytes.size.toLong() -> target
                noRoom(folder, image) -> null
                else -> try {
                    store.save(image)
                } catch (_: IOException) {
                    null
                } catch (_: ToolException) {
                    null
                }
            }
        }
    }

    /** Whether [image] wasn't saved because the pictures of chat [chatId] would go over [maxChatBytes]. */
    suspend fun full(chatId: String, image: PreparedImage): Boolean = lock.withLock {
        withContext(Dispatchers.IO) { safe(chatId)?.let { noRoom(File(root, it), image) } == true }
    }

    private fun noRoom(folder: File, image: PreparedImage) = folder.listFiles().orEmpty().sumOf { it.length() } + image.bytes.size > maxChatBytes

    /** [sweep] in the background, after chats were deleted ([dev.locus.core.data.repository.ConversationRepository.forgetDeleted]). */
    fun sweepSoon() {
        background.launch { sweep() }
    }

    /** Waits until every [sweepSoon] started so far has finished (tests check the files). */
    suspend fun awaitSweeps() {
        background.coroutineContext[Job]!!.children.toList().forEach { it.join() }
    }

    /**
     * For each folder whose chat is gone: deletes the files no remaining message names, then the folder if it's
     * empty. [atStart] also deletes the `.tmp` files a process that died mid-write left. Finds no such folder,
     * it reads no messages; a database error deletes nothing; a restore that may still roll back skips it.
     *
     * The messages are read outside the lock, so saves don't wait on that scan. Only
     * files that were there before the scan can go: one saved meanwhile is left for the next sweep, whatever its folder.
     * Returns how many files went.
     */
    suspend fun sweep(atStart: Boolean = false): Int = withContext(Dispatchers.IO) {
        if (!restoreSettled()) return@withContext 0
        // Under the lock no copy is being written, so every temporary file is a leftover.
        if (atStart) lock.withLock { folders().forEach { f -> f.listFiles { x -> x.name.endsWith(TEMP) }?.forEach(File::delete) } }
        // What's there now: only these may be deleted.
        val before = folders().filter { safe(it.name) != null }.associate { it.name to it.listFiles().orEmpty().map(File::getName).toSet() }
        if (before.isEmpty()) return@withContext 0
        // Every read before any delete: a failure part-way deletes nothing.
        val named = read { orphansOf(before.keys) } ?: return@withContext 0
        lock.withLock {
            var deleted = 0
            for ((id, names) in named) {
                val folder = File(root, id)
                before.getValue(id).filter { it !in names }.forEach { if (File(folder, it).delete()) deleted++ }
                if (folder.list().isNullOrEmpty()) folder.delete()
            }
            deleted
        }
    }

    private fun folders(): List<File> = root.listFiles { f -> f.isDirectory }.orEmpty().toList()

    /** Each of [ids] whose chat is gone, with the file names messages still name in its folder. */
    private suspend fun orphansOf(ids: Set<String>): Map<String, Set<String>> {
        val existing = ids.toList().chunked(ID_CHUNK).flatMap { rows.existing(it) }.toSet()
        val gone = ids - existing
        if (gone.isEmpty()) return emptyMap()
        val named = HashMap<String, MutableSet<String>>()
        // Folder by folder, so only messages that show a deleted chat's pictures (its forks') are ever in memory.
        for (id in gone) rows.mentioning("$DIR/$id/").forEach { json ->
            MENTION.findAll(json).forEach { m -> if (m.groupValues[1] == id) named.getOrPut(id) { HashSet() } += m.groupValues[2] }
        }
        return gone.associateWith { named[it].orEmpty() }
    }

    /** [block]'s value, or null when the database failed. */
    private suspend fun <T> read(block: suspend () -> T): T? = runCatching { block() }
        .onFailure { if (it is CancellationException) throw it }
        .getOrNull()

    companion object {
        const val DIR = dev.locus.core.model.ConnectorPictures.DIR
        const val MAX_CHAT_BYTES = 100L * 1024 * 1024
        private const val TEMP = ".tmp"

        /** Well under SQLite's bound-variable limit. */
        private const val ID_CHUNK = 500

        /** A kept file named in a message: its chat's folder and its name as [ToolImageStore] writes it. */
        private val MENTION = Regex("$DIR/([A-Za-z0-9_.:-]{1,128})/([0-9a-f]{64}\\.(?:png|jpg))")

        /** A chat id as a folder name, the rule [dev.locus.core.browser.BrowserPages] keeps (UUIDs, `imported-…`). */
        internal fun safe(id: String): String? = id.takeIf { SAFE.matches(it) && it.trim('.').isNotEmpty() }

        private val SAFE = Regex("[A-Za-z0-9_.:-]{1,128}")
    }
}
