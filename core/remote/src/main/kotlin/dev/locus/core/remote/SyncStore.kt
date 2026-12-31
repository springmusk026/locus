package dev.locus.core.data.remote

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Where a sync writes down each change around making it, so the next sync can tell what one that was cut off had
 * done ([SyncStore]). A write that fails throws, so the sync stops before the change it describes.
 */
interface SyncJournal {
    /** Changes about to be made at these paths. [durable]: on disk before this returns, as a change on the machine follows. */
    fun intents(batch: Map<String, SyncState.Pending>, durable: Boolean) = Unit

    /** Both sides now have [synced] at [path]; its intent is done. */
    fun agreed(path: String, synced: SyncState.Synced) = Unit

    /** [path] is neither known nor pending any more. */
    fun forgotten(path: String) = Unit

    /** [path]'s intent is done with; what the state knows of it stays. */
    fun settled(path: String) = Unit

    companion object {
        /** Writes nothing: a sync cut off loses what it did since the last save, as before #808. */
        val NONE: SyncJournal = object : SyncJournal {}
    }
}

/**
 * One project's last agreed state ([file], JSON) and the journal next to it (`<name>.journal`, JSON lines).
 * [load] is the state plus a replay of the journal; [save] writes the whole state atomically and then deletes the
 * journal (a compaction). In between, a sync only appends to the journal, so a project of 10,000 files isn't
 * rewritten per file, and what a sync cut off had already done is known to the next one.
 *
 * The journal's first line names the state it was written against (gen, host, folder). A journal written against
 * another state is ignored: one left by a crash between [save]'s rename and its delete, or from another machine.
 * A torn or unreadable line ends the replay there.
 */
class SyncStore(val file: File) {
    val journalFile: File = File(file.parentFile, file.name.removeSuffix(".json") + ".journal")

    /** The saved state's gen as last read or written here; -1 until then. */
    @Volatile private var savedGen = -1L

    fun load(): SyncState {
        val saved = readState()
        savedGen = saved?.gen ?: 0
        val journal = JournalFile.read(journalFile)
        val header = journal.header
        // No state file yet (a first sync cut off): gen 0 for the machine and folder the journal names.
        val base = saved ?: header?.let { SyncState(it.hostId.orEmpty(), it.folder.orEmpty()) } ?: SyncState()
        return if (header != null && header.isFor(base)) journal.replay(base) else base
    }

    /** Writes [state] as the new last agreed state, with the next gen, and drops the journal. Returns what was written. */
    fun save(state: SyncState): SyncState {
        val before = if (savedGen >= 0) savedGen else readState()?.gen ?: 0
        val next = state.copy(gen = maxOf(state.gen, before) + 1)
        // The rename is on disk (AtomicFiles syncs the folder) before the journal goes.
        AtomicFiles.write(file, json.encodeToString(SyncState.serializer(), next))
        savedGen = next.gen
        journalFile.delete()
        return next
    }

    /** The journal of a sync starting from [base], the state [load] or [save] returned. */
    fun journal(base: SyncState): SyncJournal = JournalFile(journalFile, base)

    fun delete() {
        file.delete()
        journalFile.delete()
        AtomicFiles.tmp(file).delete()
        savedGen = -1
    }

    private fun readState(): SyncState? =
        if (file.isFile) runCatching { json.decodeFromString(SyncState.serializer(), file.readText()) }.getOrNull() else null

    internal companion object {
        val json = Json { ignoreUnknownKeys = true }
    }
}

/** One journal line. The first is a [HEADER]; the rest are what [SyncJournal] was told, in order. */
@Serializable
internal data class JournalLine(
    val op: String,
    val gen: Long? = null,
    val hostId: String? = null,
    val folder: String? = null,
    val path: String? = null,
    val synced: SyncState.Synced? = null,
    val batch: Map<String, SyncState.Pending>? = null,
) {
    fun isFor(state: SyncState) = op == HEADER && gen == state.gen && hostId == state.hostId && folder == state.folder

    /** Whether the line has what its [op] needs: one that doesn't is read as unreadable. */
    fun isWhole(): Boolean = when (op) {
        HEADER -> gen != null
        INTENTS -> batch != null
        AGREED -> path != null && synced != null
        FORGOTTEN, SETTLED -> path != null
        else -> false
    }

    companion object {
        const val HEADER = "header"
        const val INTENTS = "intents"
        const val AGREED = "agreed"
        const val FORGOTTEN = "forgotten"
        const val SETTLED = "settled"
    }
}

/** A sync's journal: appends (several uploads finish at once, so one at a time), and reading one back. */
internal class JournalFile(private val file: File, private val base: SyncState) : SyncJournal {
    private val lock = Any()
    private var started = false

    override fun intents(batch: Map<String, SyncState.Pending>, durable: Boolean) {
        if (batch.isNotEmpty()) append(JournalLine(JournalLine.INTENTS, batch = batch), durable)
    }

    override fun agreed(path: String, synced: SyncState.Synced) = append(JournalLine(JournalLine.AGREED, path = path, synced = synced))

    override fun forgotten(path: String) = append(JournalLine(JournalLine.FORGOTTEN, path = path))

    override fun settled(path: String) = append(JournalLine(JournalLine.SETTLED, path = path))

    private fun append(line: JournalLine, durable: Boolean = false) = synchronized(lock) {
        if (!started) {
            start()
            started = true
        }
        FileOutputStream(file, true).use { out ->
            out.write((SyncStore.json.encodeToString(JournalLine.serializer(), line) + "\n").toByteArray())
            if (durable) out.fd.sync()
        }
    }

    /**
     * Goes on with the journal if it was written against [base], cut back to its last whole line so a torn one
     * doesn't swallow the next; otherwise starts it afresh with a header for [base].
     */
    private fun start() {
        val read = read(file)
        if (read.header?.isFor(base) == true) {
            if (read.validLength < file.length()) RandomAccessFile(file, "rw").use { it.setLength(read.validLength) }
            return
        }
        file.parentFile?.mkdirs()
        val header = JournalLine(JournalLine.HEADER, gen = base.gen, hostId = base.hostId, folder = base.folder)
        FileOutputStream(file).use { out ->
            out.write((SyncStore.json.encodeToString(JournalLine.serializer(), header) + "\n").toByteArray())
            out.fd.sync()
        }
        // The new journal's name is on disk too, or a crash could lose the file with its intents.
        AtomicFiles.syncDir(file.parentFile)
    }

    /** A journal as read: its header, the whole lines after it, and the length they take. */
    class Read(val header: JournalLine?, private val lines: List<JournalLine>, val validLength: Long) {
        /** [base] with every line applied in order. */
        fun replay(base: SyncState): SyncState {
            val files = base.files.toMutableMap()
            val pending = base.pending.toMutableMap()
            for (line in lines) {
                val path = line.path.orEmpty()
                when (line.op) {
                    JournalLine.INTENTS -> pending.putAll(line.batch.orEmpty())
                    JournalLine.AGREED -> line.synced?.let { files[path] = it }
                    JournalLine.FORGOTTEN -> files.remove(path)
                }
                if (line.op != JournalLine.INTENTS) pending.remove(path)
            }
            return base.copy(files = files, pending = pending)
        }
    }

    companion object {
        /** Reads [file] up to its first torn or unreadable line. No header first: nothing is used. */
        fun read(file: File): Read {
            val bytes = if (file.isFile) file.readBytes() else ByteArray(0)
            val lines = mutableListOf<JournalLine>()
            var at = 0
            while (at < bytes.size) {
                val end = bytes.indexOf('\n'.code.toByte(), at)
                val line = if (end < 0) null else parse(String(bytes, at, end - at, Charsets.UTF_8))
                if (line == null || (lines.isEmpty() != (line.op == JournalLine.HEADER))) break
                lines += line
                at = end + 1
            }
            val header = lines.firstOrNull()
            return Read(header, lines.drop(1), if (header == null) 0 else at.toLong())
        }

        private fun parse(text: String): JournalLine? =
            runCatching { SyncStore.json.decodeFromString(JournalLine.serializer(), text) }.getOrNull()?.takeIf { it.isWhole() }

        private fun ByteArray.indexOf(b: Byte, from: Int): Int {
            for (i in from until size) if (this[i] == b) return i
            return -1
        }
    }
}

/** Whole-file writes that are on disk and in place, or not at all. */
internal object AtomicFiles {
    /** How a folder is synced; a seam so tests can see when. */
    internal var dirSync: (File) -> Unit = ::forceDir

    fun tmp(file: File) = File(file.path + ".tmp")

    /** Makes the names in [dir] (a new file, a rename) durable. Some platforms refuse to open a folder: then nothing. */
    fun syncDir(dir: File?) {
        if (dir != null) dirSync(dir)
    }

    private fun forceDir(dir: File) {
        try {
            java.nio.channels.FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        } catch (_: java.io.IOException) {
            // Not supported here (a folder can't be opened, as on Windows).
        }
    }

    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = tmp(file)
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray())
            out.fd.sync()
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        syncDir(file.parentFile)
    }
}
