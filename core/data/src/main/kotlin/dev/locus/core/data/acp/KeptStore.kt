package dev.locus.core.data.acp

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.locus.core.data.di.IoDispatcher
import dev.locus.core.data.repository.deleteSaved
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The runs of kept agents ([KeptRun]) while their turns run, one JSON file per chat in no-backup storage, as
 * [ExternalQueueStore] keeps the queues: no database change, and a restored backup never attaches to anything. A file
 * holds the last two saves with their numbers, and the transcript says which it belongs to
 * ([ExternalTranscript.kept]): the run is saved first, so wherever Android ends Locus the transcript finds its own. Also
 * the runs still to be stopped on a machine that couldn't be reached ([Orphan]). [dir] null keeps nothing (tests).
 */
@Singleton
class KeptStore(private val dir: File?, private val io: CoroutineDispatcher = Dispatchers.IO) {
    @Inject constructor(@ApplicationContext context: Context, @IoDispatcher io: CoroutineDispatcher) : this(File(context.noBackupFilesDir, DIR), io)

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private val runs = ListSerializer(Saved.serializer())

    @Serializable
    private data class Saved(val number: Long, val run: KeptRun)

    /** A run on [hostId] to stop when it can be reached. */
    @Serializable
    data class Orphan(val hostId: String, val chatId: String, val run: String)

    /** The run saved for [chatId] as [number]; null when it isn't there. */
    suspend fun load(chatId: String, number: Long): KeptRun? = locked { read(fileOf(chatId), runs).firstOrNull { it.number == number }?.run }

    /** Keeps [run] as [chatId]'s save [number], with the one before it; null: no turn runs any more, the file goes. */
    suspend fun save(chatId: String, number: Long, run: KeptRun?) = locked {
        val before = if (run == null) emptyList() else read(fileOf(chatId), runs).filter { it.number != number }.takeLast(1)
        write(fileOf(chatId), before + listOfNotNull(run?.let { Saved(number, it) }), runs)
    }

    /** Deletes what is kept for deleted chat [chatId], a temporary file a [save] cut short left included; false when some of it is still there. */
    suspend fun forget(chatId: String): Boolean = locked { dir?.takeIf { SAFE_ID.matches(chatId) }?.deleteSaved(chatId, SUFFIX) != false }

    suspend fun orphans(hostId: String): List<Orphan> = locked { orphans().filter { it.hostId == hostId } }

    suspend fun addOrphan(orphan: Orphan) = locked { write(fileOf(ORPHANS), (orphans() + orphan).distinct().takeLast(MAX_ORPHANS), ListSerializer(Orphan.serializer())) }

    suspend fun dropOrphan(orphan: Orphan) = locked { write(fileOf(ORPHANS), orphans() - orphan, ListSerializer(Orphan.serializer())) }

    private suspend fun <T> locked(block: () -> T): T = withContext(io) { lock.withLock { block() } }

    private fun orphans(): List<Orphan> = read(fileOf(ORPHANS), ListSerializer(Orphan.serializer()))

    private fun <T> read(file: File?, serializer: KSerializer<List<T>>): List<T> =
        file?.takeIf { it.isFile }?.let { runCatching { json.decodeFromString(serializer, it.readText()) }.getOrNull() }.orEmpty()

    /** Replaces [file] whole; nothing in it deletes it. Throws when it can't: the caller then has nothing to attach to. */
    private fun <T> write(file: File?, list: List<T>, serializer: KSerializer<List<T>>) {
        if (file == null) return
        if (list.isEmpty()) {
            file.delete()
        } else {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(json.encodeToString(serializer, list))
            if (!tmp.renameTo(file)) throw java.io.IOException("Couldn't save ${file.name}")
        }
    }

    private fun fileOf(name: String): File? = dir?.takeIf { SAFE_ID.matches(name) }?.let { File(it, name + SUFFIX) }

    private companion object {
        const val DIR = "kept-agents"
        const val SUFFIX = ".json"
        const val ORPHANS = "_to-stop"
        const val MAX_ORPHANS = 50
        val SAFE_ID = Regex("[A-Za-z0-9_-]{1,80}")
    }
}
