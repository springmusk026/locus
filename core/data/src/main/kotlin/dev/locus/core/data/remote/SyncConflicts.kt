package dev.locus.core.data.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Files of one project that had changed on both the phone and its machine when they were synced. The machine's
 * version is in the project and the phone's is in the workspace trash. Kept until the user dismisses it.
 */
data class SyncConflict(
    /** The machine's name, as the user typed it. */
    val alias: String,
    /** The files' workspace-relative project paths, oldest first, without duplicates. */
    val paths: List<String>,
)

/**
 * Every project's [SyncConflict], kept in [dir] (Locus's `remote-sync` folder, one `<hash>.conflicts.json` per project,
 * so a restore that drops the sync state drops these too). [add] is on disk, written atomically, before it returns:
 * a sync calls it before it replaces the phone's copy. Besides what the user sees ([flow], until [dismiss]), each
 * project keeps the paths the agent hasn't been told of yet ([untold], until [told]).
 *
 * Thread-safe. Files are read on first use, off the main thread for [flow].
 */
class SyncConflicts(private val dir: File) {
    @Serializable
    private data class Record(val projectId: String, val alias: String, val paths: List<String> = emptyList(), val untold: List<String> = emptyList())

    private val lock = Any()
    private var records: MutableMap<String, Record>? = null
    private val state = MutableStateFlow<Map<String, SyncConflict>>(emptyMap())
    private val readOnly = state.asStateFlow()
    private val loading = AtomicBoolean()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Per project id, what the user hasn't dismissed. Loaded in the background on first use. */
    val flow: StateFlow<Map<String, SyncConflict>>
        get() {
            if (loading.compareAndSet(false, true)) scope.launch { synchronized(lock) { loaded() } }
            return readOnly
        }

    /** Records [paths] of [projectId] on [alias] as changed on both sides; on disk when this returns. */
    fun add(projectId: String, alias: String, paths: List<String>) = update(projectId) { old ->
        Record(projectId, alias, (old?.paths.orEmpty() + paths).distinct(), (old?.untold.orEmpty() + paths).distinct())
    }

    /** The user has seen [projectId]'s conflicts. The agent may still be told of them. */
    fun dismiss(projectId: String) = update(projectId) { it?.copy(paths = emptyList()) }

    /** The project is unlinked or gone: all of it goes. */
    fun remove(projectId: String) = update(projectId) { null }

    /** [projectId]'s paths the agent hasn't been told of, oldest first. */
    fun untold(projectId: String): List<String> = synchronized(lock) { loaded()[projectId]?.untold.orEmpty() }

    /** The agent was told of [paths]. */
    fun told(projectId: String, paths: Collection<String>) {
        if (paths.isNotEmpty()) update(projectId) { it?.copy(untold = it.untold - paths.toSet()) }
    }

    private fun update(projectId: String, change: (Record?) -> Record?) = synchronized(lock) {
        val all = loaded()
        val old = all[projectId]
        val new = change(old)?.takeIf { it.paths.isNotEmpty() || it.untold.isNotEmpty() }
        if (new == old) return@synchronized
        val file = fileOf(projectId)
        if (new == null) {
            file.delete()
            all.remove(projectId)
        } else {
            AtomicFiles.write(file, SyncStore.json.encodeToString(Record.serializer(), new))
            all[projectId] = new
        }
        publish(all)
    }

    /** Must hold [lock]. */
    private fun loaded(): MutableMap<String, Record> = records ?: read().also {
        records = it
        publish(it)
    }

    private fun read(): MutableMap<String, Record> {
        val found = dir.listFiles { f -> f.name.endsWith(SUFFIX) }.orEmpty().mapNotNull { f ->
            runCatching { SyncStore.json.decodeFromString(Record.serializer(), f.readText()) }.getOrNull()
        }
        return found.associateBy { it.projectId }.toMutableMap()
    }

    private fun publish(all: Map<String, Record>) {
        state.value = all.values.filter { it.paths.isNotEmpty() }.associate { it.projectId to SyncConflict(it.alias, it.paths) }
    }

    private fun fileOf(projectId: String): File {
        val hash = MessageDigest.getInstance("SHA-256").digest(projectId.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(dir, hash.take(NAME_CHARS) + SUFFIX)
    }

    private companion object {
        const val SUFFIX = ".conflicts.json"
        const val NAME_CHARS = 24
    }
}
