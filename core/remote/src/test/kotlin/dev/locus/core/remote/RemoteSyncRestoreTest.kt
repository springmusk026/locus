package dev.locus.core.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A restore swaps the phone's workspace for an older copy and drops the sync state ([dev.locus.core.data.backup.PendingRestore]).
 * The next run's sync must not overwrite or delete what is newer on the machine.
 */
class RemoteSyncRestoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val workspace by lazy { tmp.newFolder("workspace") }
    private val project by lazy { File(workspace, "app").apply { mkdirs() } }
    private val tmpParent by lazy { tmp.newFolder("cache", "remote-sync") }

    /** A machine's folder in memory whose listing, stats and uploads agree with each other. */
    private class MachineFs : RemoteFs {
        val content = java.util.TreeMap<String, ByteArray>()
        private val mtimes = mutableMapOf<String, Long>()
        private var clock = 100L
        val uploads = mutableListOf<String>()
        val removed = mutableListOf<String>()

        /** Paths the listing leaves out though they exist (a file over 100 MB, a link, a skipped name). */
        val unlisted = mutableSetOf<String>()

        /** Paths whose stat fails (permission, I/O) instead of answering. */
        val statFails = mutableSetOf<String>()
        var scans = 0

        fun text(name: String) = content["$ROOT/$name"]?.toString(Charsets.UTF_8)

        override suspend fun list(dir: String): List<RemoteEntry>? {
            if (dir == ROOT) scans++
            val below = content.keys.filter { it.startsWith("$dir/") && it !in unlisted }.map { it.removePrefix("$dir/") }
            if (below.isEmpty() && dir != ROOT) return null
            return below.map { it.substringBefore('/') }.distinct().map { name ->
                if (below.any { it.startsWith("$name/") }) {
                    RemoteEntry(name, RemoteEntry.Kind.DIR, RemoteStat(0, 0, false))
                } else {
                    RemoteEntry(name, RemoteEntry.Kind.FILE, stat("$dir/$name")!!)
                }
            }
        }

        override suspend fun stat(path: String): RemoteStat? {
            if (path in statFails) throw java.io.IOException("SFTP: $path: Permission denied")
            return content[path]?.let { RemoteStat(it.size.toLong(), mtimes.getOrDefault(path, 1L), false) }
        }

        override suspend fun upload(path: String, source: () -> InputStream, executable: Boolean): RemoteStat {
            content[path] = source().use { it.readBytes() }
            mtimes[path] = ++clock
            uploads += path
            return stat(path)!!
        }

        override suspend fun download(path: String, sink: OutputStream, maxBytes: Long): Long {
            val bytes = content.getValue(path)
            sink.write(bytes)
            return bytes.size.toLong()
        }

        override suspend fun readFrom(path: String, offset: Long, maxBytes: Int) = ByteArray(0)
        override suspend fun mkdirs(path: String) = Unit
        override suspend fun remove(path: String) {
            content.remove(path)
            removed += path
        }
    }

    private val fs = MachineFs()

    /** What the phone had at a path just before a pulled change replaced it: [RemoteExecution] puts it in the workspace trash. */
    private val phoneCopiesReplaced = mutableMapOf<String, String>()

    private fun sync() = RemoteSync(fs, project, ROOT, SyncRules(null), emptyList(), tmpParent, anchor = workspace)

    private val apply = { path: String, target: File, downloaded: File?, _: PulledChange.Kind ->
        if (target.isFile) phoneCopiesReplaced[path] = target.readText()
        if (downloaded == null) target.delete() else downloaded.copyTo(target, overwrite = true)
        Unit
    }

    private fun write(name: String, text: String) = File(project, name).apply { parentFile.mkdirs() }.writeText(text)

    private fun read(name: String) = File(project, name).readText()

    /** The state after a run: up, then down, as [RemoteExecution] does. */
    private suspend fun run(state: SyncState): Pair<SyncState, SyncReport> {
        val (afterUp, up) = sync().up(state)
        val (afterDown, down) = sync().down(afterUp, apply)
        return afterDown to up.copy(pulled = down.pulled)
    }

    @Test
    fun `after a restore dropped the sync state nothing newer on the machine is overwritten or deleted`() = runBlocking {
        // 1. A project synced, then the backup is taken.
        write("a.txt", "A1")
        write("b.txt", "B1")
        val (state1, _) = run(SyncState())
        val backup = tmp.newFolder("backup")
        project.copyRecursively(backup)

        // 2. Later on the phone: a file added, another changed; synced.
        write("c.txt", "C1")
        write("a.txt", "A2")
        val (state2, _) = run(state1)
        assertEquals(mapOf("a.txt" to "A2", "b.txt" to "B1", "c.txt" to "C1"), mapOf("a.txt" to fs.text("a.txt"), "b.txt" to fs.text("b.txt"), "c.txt" to fs.text("c.txt")))
        assertTrue(state2.files.keys.containsAll(listOf("a.txt", "b.txt", "c.txt")))

        // 3. The restore: the workspace is the step-1 copy, and the sync state is gone.
        project.deleteRecursively()
        backup.copyRecursively(project)
        fs.uploads.clear()

        // 4. The next run.
        val (afterUp, upReport) = sync().up(SyncState())
        assertEquals(emptyList(), fs.uploads, "nothing is uploaded over the machine's files")
        assertEquals(emptyList(), fs.removed, "nothing is removed on the machine")
        assertEquals(setOf("a.txt", "b.txt"), upReport.keptOnMachine.toSet())
        assertEquals(0, upReport.uploaded)
        assertEquals(0, upReport.removedRemote)
        assertEquals("A2", fs.text("a.txt"), "the newer file keeps its content on the machine")
        assertEquals("C1", fs.text("c.txt"))

        val (_, down) = sync().down(afterUp, apply)
        assertEquals("A2", read("a.txt"), "the machine's version comes to the phone")
        assertEquals("C1", read("c.txt"))
        assertEquals("A1", phoneCopiesReplaced["a.txt"], "the phone's copy was still there for the workspace to trash")
        assertEquals(setOf("a.txt", "c.txt"), down.pulled.map { it.path }.toSet())
        assertEquals("A2", fs.text("a.txt"))
        assertEquals(emptyList(), fs.removed)
    }

    @Test
    fun `a file the machine doesn't have is still uploaded with an empty state`() = runBlocking {
        write("only-here.txt", "new")
        val (_, report) = sync().up(SyncState())
        assertEquals("new", fs.text("only-here.txt"))
        assertEquals(1, report.uploaded)
        assertEquals(emptyList(), report.keptOnMachine)
    }

    @Test
    fun `an empty state deletes nothing on the machine`() = runBlocking {
        fs.content["$ROOT/theirs.txt"] = "x".toByteArray()
        val (_, report) = sync().up(SyncState())
        assertEquals(0, report.removedRemote)
        assertEquals("x", fs.text("theirs.txt"))
    }

    @Test
    fun `a file the state knows is still uploaded when it changes`() = runBlocking {
        write("a.txt", "A1")
        val (state, _) = run(SyncState())
        write("a.txt", "A2-longer")
        val (_, report) = sync().up(state)
        assertEquals("A2-longer", fs.text("a.txt"))
        assertEquals(1, report.uploaded)
    }

    @Test
    fun `a lookup that fails is not read as no file, and nothing is uploaded over it`() = runBlocking {
        write("a.txt", "mine")
        fs.content["$ROOT/a.txt"] = "theirs".toByteArray()
        fs.statFails += "$ROOT/a.txt"
        assertFailsWith<java.io.IOException> { sync().up(SyncState()) }
        assertEquals("theirs", fs.text("a.txt"))
        assertEquals(emptyList(), fs.uploads)
    }

    @Test
    fun `a delete is not done on a machine whose stat fails`() = runBlocking {
        write("a.txt", "A1")
        val (state, _) = run(SyncState())
        File(project, "a.txt").delete()
        fs.statFails += "$ROOT/a.txt"
        assertFailsWith<java.io.IOException> { sync().up(state) }
        assertEquals("A1", fs.text("a.txt"))
        assertEquals(emptyList(), fs.removed)
    }

    @Test
    fun `with many new files one the scan leaves out is still not overwritten`() = runBlocking {
        repeat(RemoteSync.STAT_ONE_BY_ONE + 1) { write("f$it.txt", "phone $it") }
        // On the machine, a file the listing leaves out (over 100 MB, say) at one of those paths.
        fs.content["$ROOT/f7.txt"] = "big on the machine".toByteArray()
        fs.unlisted += "$ROOT/f7.txt"
        val (_, report) = sync().up(SyncState())
        assertTrue(fs.scans > 0, "this many take a scan")
        assertEquals("big on the machine", fs.text("f7.txt"))
        assertEquals(listOf("f7.txt"), report.keptOnMachine)
        assertEquals(RemoteSync.STAT_ONE_BY_ONE, report.uploaded)
    }

    private companion object {
        const val ROOT = "/home/u/app"
    }
}
