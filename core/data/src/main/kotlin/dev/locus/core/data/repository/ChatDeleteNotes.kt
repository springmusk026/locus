package dev.locus.core.data.repository

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.backup.PendingRestore
import dev.locus.core.model.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.CoroutineContext

/**
 * What a chat delete under way still has to take with it once the chats' rows are gone. Ids and names only, never
 * anything a chat says.
 */
@Serializable
data class ChatDeleteNote(
    /** The chats that may go, helpers included, each with the turns whose edit histories go with it. */
    val chats: Map<String, List<String>>,
    /** A coding agent's chat: its queue, run and files go too. */
    val external: Boolean = false,
    /** Saved long outputs (`.locus/out/<name>`) that go with a temporary chat. */
    val outputs: Set<String> = emptySet(),
)

/**
 * The chat deletes under way, one small file each in no-backup storage (docs/design/chat-selection.md, "A delete ends
 * whole"): written just before the chats' rows go, dropped once everything kept beside them is gone too. A file still
 * there at a start is a delete the last process didn't finish ([ChatDeleter.finishCutShort]).
 *
 * Only a chat named here is ever cleaned up, and only while the database has no such chat. Cleaning up whatever has no
 * chat would need no note, but "no such chat" is also what a database that isn't ready, a restore that may still be
 * rolled back, and a chat about to be created look like.
 *
 * While a restore can still be rolled back ([settled] false) nothing is handed out: the database in place may not be
 * the one that stays. The notes themselves survive a restore; a chat it brought back is there, so it's left alone.
 *
 * [dir] null keeps nothing (tests that don't need it).
 */
@Singleton
class ChatDeleteNotes(
    private val dir: File?,
    private val io: CoroutineContext = Dispatchers.IO,
    private val settled: () -> Boolean = { true },
    /** Makes each change of a file; a test stops here. */
    private val change: (() -> Unit) -> Unit = { it() },
) {
    @Inject constructor(@ApplicationContext context: Context) : this(
        File(context.noBackupFilesDir, DIR),
        settled = { !PendingRestore.forApp(context).swapInProgress() },
    )

    /** A [note] and the name of its file. */
    class Open internal constructor(val note: ChatDeleteNote, internal val name: String)

    /** This process's own notes: their deletes finish them. */
    private val mine: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Keeps [note]. One that can't be written (a full disk) doesn't stop the delete, which then only this process can finish. */
    suspend fun open(note: ChatDeleteNote): Open = withContext(io) {
        val name = UUID.randomUUID().toString()
        mine += name
        if (dir != null) {
            runCatchingCancellable {
                change {
                    dir.mkdirs()
                    val tmp = File(dir, name + TEMP)
                    tmp.writeText(Json.encodeToString(ChatDeleteNote.serializer(), note))
                    if (!tmp.renameTo(File(dir, name + SUFFIX))) throw IOException("Couldn't keep the note of a delete")
                }
            }
        }
        Open(note, name)
    }

    /** [open]'s delete is whole. */
    suspend fun drop(open: Open) {
        withContext(io) { runCatchingCancellable { change { dir?.let { File(it, open.name + SUFFIX).delete() } } } }
    }

    /** The notes earlier processes left; none while a restore may still be rolled back. */
    suspend fun left(): List<Open> = withContext(io) {
        val files = dir?.listFiles().orEmpty().filter { it.name.substringBeforeLast('.') !in mine }
        if (files.isEmpty() || !settled()) emptyList() else files.mapNotNull(::read)
    }

    /** One that makes no sense names nothing, and goes; one the disk can't give right now stays for the next start. */
    private fun read(file: File): Open? {
        val text = if (file.name.endsWith(SUFFIX)) runCatching { file.readText() }.getOrElse { return null } else ""
        val note = runCatching { json.decodeFromString(ChatDeleteNote.serializer(), text) }.onFailure { file.delete() }.getOrNull()
        return note?.let { Open(it, file.name.removeSuffix(SUFFIX)) }
    }

    companion object {
        const val DIR = "chat-deletes"
        private const val SUFFIX = ".json"
        private const val TEMP = ".tmp"
        private val json = Json { ignoreUnknownKeys = true }
    }
}
