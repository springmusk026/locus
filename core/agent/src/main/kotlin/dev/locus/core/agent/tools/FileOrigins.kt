package dev.locus.core.agent.tools

import dev.locus.core.agent.FileOrigin
import dev.locus.core.agent.ToolException
import dev.locus.core.model.FileTrees
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.lang.ref.WeakReference

/**
 * Which files hold content from outside, and where it came from ([FileOrigin]; docs/design/taint.md, "Files from
 * outside"). One small JSON [file] beside the workspace, never in it: the file tools can't name it and Linux doesn't
 * see it.
 *
 * Files are known by key ([Workspace.originKey]): the real path below the workspace, so a link or another spelling of a
 * path finds the same record; `/connected:<id>/…` for a connected folder's; `/trash/<id>/…` for a kept earlier version,
 * whose records are with it in the trash ([KeptOrigins]).
 * A key ending in "/" stands for everything in that folder, and "" for everything. Looking one up ignores case and
 * Unicode form, since some storage does; a record is only taken away under its exact key.
 *
 * It errs towards outside. A record that can't be saved stops the change it is for. With more than [max] records, those
 * of files that are gone go first, then a folder's records become one for the whole folder ([FewerOrigins]). When there
 * is no readable record, or the workspace isn't the one it was made for (a restored backup), the files already in the
 * folders where outside files are saved ([OutsideFolders]) count as from outside.
 */
class FileOrigins internal constructor(trash: File, private val base: File, private val max: Int = MAX_RECORDS) {
    private val saved = SavedOrigins(File(trash.path + ".origins.json"), base)
    private val kept = KeptOrigins(trash)

    /** Whether two connected folders, by id, are or may be one inside the other, so that one file has a key in each. */
    @Volatile
    internal var overlap: (id: String, other: String) -> Boolean = { _, _ -> false }

    /** Filled on first use, off the main thread like every file tool. */
    private val records: MutableMap<String, FileOrigin> by lazy(LazyThreadSafetyMode.NONE) { saved.read(max) }

    /** The keys marked since Locus started: their files may not be written yet, so they never count as gone. */
    private val fresh = HashSet<String>()

    /** A record made since the last save that worked isn't on disk: the next one that must be saved tries again. */
    private var unsaved = false

    /** [records] by [folded] key; null after a change. */
    private var index: OriginIndex? = null
    private val known: OriginIndex
        @Synchronized get() = index ?: OriginIndex(records).also { index = it }

    /** Where the content of the file (or folder) [key] came from, or null when nothing says it came from outside. */
    fun of(key: String): FileOrigin? {
        if (isKept(key)) return OriginIndex(kept.read(key)).here(key)
        val known = known
        // Not while others wait: a storage app may be asked.
        return strongest(listOfNotNull(known.here(key), known.elsewhere(key, overlap)))
    }

    /** Remembers that [key] holds content from [origin] too; what it held before still counts. Throws when that can't be saved. */
    fun mark(key: String, origin: FileOrigin) = mark(listOf(key), origin)

    /** [mark] for each of [keys], saved once; not at all when equal or stronger records cover them. */
    @Synchronized
    fun mark(keys: Collection<String>, origin: FileOrigin) {
        val news = keys.filter { key -> listOfNotNull(records[key], covering(key)).none { it.rank <= origin.rank } }
        news.forEach { put(it, origin) }
        if (news.isNotEmpty() || (unsaved && keys.isNotEmpty())) save(required = true)
    }

    /** What the records of the folders above [key], spelled as it is, say. */
    private fun covering(key: String): FileOrigin? = strongest((foldersOf(key) + "").mapNotNull(records::get))

    /** The whole of the file [key] was just written: it holds [origin], or nothing from outside when null, whatever it held before. */
    @Synchronized
    fun replaced(key: String, origin: FileOrigin?) {
        val covered = origin == null || covering(key)?.let { it.rank <= origin.rank } == true
        val changed = if (covered) records.remove(key) != null else (records[key] != origin).also { if (it) put(key, origin!!) }
        if (changed || (unsaved && origin != null)) save(required = origin != null)
    }

    /** [to] is about to hold what [from] does, a file or a folder with everything in it: it gets the same records, and loses its own. */
    fun copied(from: String, to: String) {
        val elsewhere = known.elsewhere(from, overlap)
        synchronized(this) {
            // Compared folded, by path part: a record may be spelled another way than [from] is now.
            val depth = from.count { it == '/' } + 1
            val inside = (if (isKept(from)) kept.read(from) else records).filterKeys { isAt(folded(it), folded(from)) }
                .map { (k, origin) -> (listOf(to) + k.split('/').drop(depth)).joinToString("/") to origin }
            // A record of a folder above [from] covers it too, and won't cover [to].
            val above = if (isKept(from)) null else known.here(from.substring(0, from.lastIndexOf('/') + 1))
            val covering = strongest(listOfNotNull(elsewhere, above))?.let { listOf(to to it, "$to/" to it) }.orEmpty()
            val copies = (inside + covering).groupBy({ it.first }, { it.second }).mapValues { (_, origins) -> strongest(origins)!! }
            if (isKept(to)) return saving(required = true) { kept.write(to, copies) }
            val changed = records.keys.removeAll { isAt(it, to) }
            copies.forEach(::put)
            if (copies.isNotEmpty() || changed) save(required = copies.isNotEmpty())
        }
    }

    /** [read]'s result, and where the content of [key] came from: the file can be written, cleared or moved while it is read. */
    fun <T> reading(key: String, read: () -> T): Pair<T, Set<FileOrigin>> {
        val before = of(key)
        val result = read()
        return result to setOfNotNull(before, of(key))
    }

    /** Nothing is at [key], or below it, any more. */
    @Synchronized
    fun forget(key: String) {
        if (records.keys.removeAll { isAt(it, key) }) save(required = false)
    }

    private fun put(key: String, origin: FileOrigin) {
        records[key] = origin
        fresh += key
    }

    /** Saves the records. Losing a removal only leaves a file marked; when an addition can't be saved ([required]), this throws. */
    private fun save(required: Boolean) {
        index = null
        if (records.size > max) FewerOrigins.fit(records, max) { !isGone(it) }
        fresh.retainAll(records.keys)
        unsaved = true
        saving(required) { saved.write(records).also { unsaved = false } }
    }

    /** Whether [key]'s file is known to be gone. Connected folders (keys with a "/" first) aren't looked at. */
    private fun isGone(key: String) = !key.startsWith("/") && key !in fresh && !FileTrees.exists(File(base, key))

    companion object {
        const val MAX_RECORDS = 2_000

        /** The key of the item kept in trash entry [id] ([Workspace.trashFolder]). */
        fun kept(id: String) = KEPT + id

        private val open = HashMap<String, WeakReference<FileOrigins>>()

        /** The records beside [trash] for the workspace [base]: one object for each, however many [Workspace]s there are, for as long as one uses it. */
        internal fun at(trash: File, base: File): FileOrigins = synchronized(open) {
            open[trash.absolutePath]?.get() ?: FileOrigins(trash, base).also { open[trash.absolutePath] = WeakReference(it) }
        }

        internal fun strongest(origins: Collection<FileOrigin>): FileOrigin? = origins.minByOrNull { it.rank }
    }
}

/** Runs [write]; when it fails and the record is [required], the change it is for stops. */
private fun saving(required: Boolean, write: () -> Unit) {
    try {
        write()
    } catch (e: IOException) {
        if (required) throw ToolException("Locus couldn't save where this content came from (${e.message ?: "the write failed"}), so it stopped here.").apply { initCause(e) }
    }
}

private const val KEPT = "/trash/"

private fun isKept(key: String) = key.startsWith(KEPT)

/**
 * The records of each kept earlier version, in its own folder of [trash]: there can be one for every edit, more than the other
 * records have room for, and they go when it does. No file means nothing from outside; one that can't be read counts as outside.
 */
private class KeptOrigins(private val trash: File) {
    private fun file(key: String) = File(trash, key.removePrefix(KEPT).substringBefore('/') + "/origins.json")

    fun read(key: String): Map<String, FileOrigin> {
        val file = file(key)
        val unknown = FileOrigin(FileOrigin.Kind.UNKNOWN)
        return if (!FileTrees.exists(file)) emptyMap() else runCatching { Json.decodeFromString<Map<String, FileOrigin>>(file.readText()) }.getOrDefault(mapOf(key to unknown, "$key/" to unknown))
    }

    fun write(key: String, records: Map<String, FileOrigin>) {
        val file = file(key)
        if (records.isNotEmpty()) FileTrees.writeReplacing(file.parentFile, file, Json.encodeToString(records))
    }
}

private fun isAt(key: String, at: String) = key == at || key.startsWith("$at/")

/** [key] as lookups compare it: storage that ignores case or Unicode form has one file under several spellings. */
private fun folded(key: String): String = java.text.Normalizer.normalize(key, java.text.Normalizer.Form.NFC).lowercase()

/** The keys of the folders [key] is in, the top one first. */
private fun foldersOf(key: String): List<String> = key.indices.filter { key[it] == '/' }.map { key.substring(0, it + 1) }

/** [records] for looking files up. */
private class OriginIndex(records: Map<String, FileOrigin>) {
    private val known = records.entries.groupBy({ folded(it.key) }, { it.value }).mapValues { (_, origins) -> FileOrigins.strongest(origins)!! }

    /** Those in connected folders, by name; a folder's under "". */
    private val connected = known.entries.filter { it.key.startsWith(CONNECTED) }.groupBy { it.key.substringAfterLast('/') }

    /** What the records of [key] itself and of the folders it is in say. */
    fun here(key: String): FileOrigin? = folded(key).let { path -> FileOrigins.strongest((foldersOf(path) + path + "").mapNotNull(known::get)) }

    /**
     * What the records of other connections that overlap [key]'s say, where the same file has another path: those of a file
     * whose path ends as this one does (one path is the end of the other), and any folder's, since how the two
     * connections lie isn't known.
     */
    fun elsewhere(key: String, overlap: (String, String) -> Boolean): FileOrigin? {
        val path = folded(key)
        if (!path.startsWith(CONNECTED)) return null
        val id = idOf(path)
        val below = path.substringAfter('/' + id)
        val found = (connected[path.substringAfterLast('/')].orEmpty() + connected[""].orEmpty()).filter { (key, _) ->
            val other = key.substringAfter('/' + idOf(key))
            idOf(key) != id && (key.endsWith("/") || below.endsWith(other) || other.endsWith(below)) && overlap(id.removePrefix(PREFIX), idOf(key).removePrefix(PREFIX))
        }
        return FileOrigins.strongest(found.map { it.value })
    }

    /** `connected:<id>`. */
    private fun idOf(key: String) = key.drop(1).substringBefore('/')

    private companion object {
        const val PREFIX = "connected:"
        const val CONNECTED = "/$PREFIX"
    }
}

/** The [file] [FileOrigins] keeps its records in, for the workspace [base]. */
private class SavedOrigins(private val file: File, private val base: File) {
    /** The file's content: [workspace] identifies the folder the records are about. */
    @Serializable
    private class Content(val workspace: String? = null, val files: Map<String, FileOrigin> = emptyMap())

    private val json = Json { ignoreUnknownKeys = true }

    fun write(records: Map<String, FileOrigin>) {
        val folder = file.absoluteFile.parentFile
        folder.mkdirs()
        FileTrees.writeReplacing(folder, file, json.encodeToString(Content.serializer(), Content(identity(), records)))
    }

    /** The records; with those for files that have none, when the file is missing, can't be read or is about another folder. */
    fun read(max: Int): MutableMap<String, FileOrigin> {
        val content = runCatching { json.decodeFromString(Content.serializer(), file.readText()) }.getOrNull()
        val found = LinkedHashMap(content?.files.orEmpty())
        if (content == null || content.workspace != identity()) {
            OutsideFolders.files(base).forEach { found.putIfAbsent(it, FileOrigin(FileOrigin.Kind.UNKNOWN)) }
            if (found.size > max) FewerOrigins.fit(found, max) { true }
            // Kept, so that a file the user puts there from now on isn't taken for one of these. If that fails, the next start looks again.
            runCatching { write(found) }
        }
        return found
    }

    /** The workspace folder's inode: another one after a restore put a new folder in its place. Null where there's none. */
    private fun identity(): String? = runCatching { java.nio.file.Files.getAttribute(base.toPath(), "unix:ino").toString() }.getOrNull()
}

/** Fewer records that still cover every file, for a full [FileOrigins]. */
internal object FewerOrigins {
    /** One in this many records makes room for new ones, so that a full record isn't folded again at each. */
    private const val FREED = 4

    /**
     * Brings [records] down to three quarters of [max]: those of files that are gone ([exists] says no) go, then the records below
     * one folder become one for that folder. The deepest folders go first, then those with the most records, and files Locus
     * wrote itself before files from outside, so that few others are covered with them; the whole workspace last of all.
     */
    fun fit(records: MutableMap<String, FileOrigin>, max: Int, exists: (String) -> Boolean) {
        val target = max - max / FREED
        records.keys.retainAll { exists(it) }
        for (top in listOf(1, 0)) {
            fold(records, target, top) { it.own }
            fold(records, target, top) { true }
        }
    }

    /** Folds the records [which] picks, from the deepest folders up to depth [top], until [target] are left. Each depth reads the records once. */
    private fun fold(records: MutableMap<String, FileOrigin>, target: Int, top: Int, which: (FileOrigin) -> Boolean) {
        if (records.size <= target) return
        for (depth in records.keys.maxOf { key -> key.count { it == '/' } } downTo top) {
            records.entries.filter { which(it.value) }.mapNotNull { (key, _) -> folderAt(key, depth)?.let { it to key } }
                .groupBy({ it.first }, { it.second }).filterValues { it.size > 1 }.entries.sortedByDescending { it.value.size }
                .forEach { (folder, inside) -> if (records.size > target) one(records, folder, inside) }
        }
    }

    private fun one(records: MutableMap<String, FileOrigin>, folder: String, inside: List<String>) {
        val origin = FileOrigins.strongest(inside.mapNotNull(records::get) + listOfNotNull(records[folder]))!!
        records.keys.removeAll(inside.toSet())
        records[folder] = origin
    }

    /** The folder [depth] levels down that [key] is in, "" being the whole workspace; null when it isn't that deep. */
    private fun folderAt(key: String, depth: Int): String? =
        if (depth == 0) "" else generateSequence(key.indexOf('/')) { key.indexOf('/', it + 1) }.takeWhile { it >= 0 }.elementAtOrNull(depth - 1)?.let { key.substring(0, it + 1) }
}

/** The folders of a workspace where Locus saves files from outside, for files it has no record of. */
internal object OutsideFolders {
    /** Folders of this name are looked for in every folder: a project's chats have their own. */
    private val ANYWHERE = listOf(listOf("inbox", "connectors"), listOf(".locus", "out"))

    /** These only at the top; elsewhere the names are ordinary ones. */
    private val AT_TOP = listOf("downloads", "browser", "inbox/agents")

    private const val MAX_FOLDERS = 20_000

    /** The files in them, as keys. Links aren't followed. */
    fun files(base: File): List<String> = (AT_TOP.map { File(base, it) } + anywhere(base))
        .filter { folder -> generateSequence(folder) { it.parentFile }.takeWhile { it != base }.none(FileTrees::isLink) }
        .flatMap { below(it).filter(File::isFile) }
        .map { it.relativeTo(base).path }

    private fun anywhere(base: File): Sequence<File> =
        (sequenceOf(base) + below(base) { !it.name.startsWith(".") && it.name != "node_modules" }.filter { it.isDirectory }).take(MAX_FOLDERS)
            .flatMap { folder -> ANYWHERE.map { (parent, name) -> File(File(folder, parent), name) } }
            .filter { it.isDirectory }

    /** Everything below [folder], without following links; [enter] says which folders to look in. */
    private fun below(folder: File, enter: (File) -> Boolean = { true }): Sequence<File> =
        folder.walkTopDown().onEnter { it == folder || (!FileTrees.isLink(it) && enter(it)) }.filter { it != folder && !FileTrees.isLink(it) }
}
